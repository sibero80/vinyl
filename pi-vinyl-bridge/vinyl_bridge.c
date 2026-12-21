/*
 * VinylBridge: Raspberry Pi Zero W Bluetooth A2DP / USB Mic -> USB FunctionFS + UDP PCM Bridge
 * with synchronized WS2812B SPI0 (GPIO 10) LED driver.
 *
 * Shared Protocol:
 *   Audio ("VIN1", 12-byte header + PCM16 stereo):
 *     [0..3]  "VIN1"
 *     [4..5]  uint16 seq
 *     [6..7]  uint16 sampleRate (44100 / 48000)
 *     [8]     uint8  channels (2)
 *     [9]     uint8  flags (bit0=capture_active, bit1=signal_present)
 *     [10..11]uint16 frameCount
 *     [12..]  int16_t stereo PCM
 *
 *   LED ("LED1", 8-byte header + RGB triplets):
 *     [0..3]  "LED1"
 *     [4]     uint8  mode
 *     [5]     uint8  brightness (0..255)
 *     [6..7]  uint16 ledCount
 *     [8..]   uint8[ledCount*3] R, G, B
 */

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <alsa/asoundlib.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/spi/spidev.h>
#include <linux/usb/functionfs.h>
#include <math.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define FRAMES_PER_PKT   256
#define MAX_LEDS         300
#define FFS_DIR          "/dev/ffs-vinyl"
#define CONF_PATH        "/etc/vinyl-bridge.conf"
#define SPI_DEV          "/dev/spidev0.0"
#define SPI_HZ           2400000

static volatile sig_atomic_t g_running = 1;

/* Config */
static int  g_led_count      = 60;
static int  g_led_brightness = 180;
static int  g_led_mode       = 0; /* 0 = Reactive, 1 = Warm Ambient, 2 = Off */
static char g_chromecast_ip[64] = "";
static int  g_udp_port       = 5000;
static int  g_led_udp_port   = 5001;
static int  g_udp_mirror     = 0;
static int  g_wifi_pause_on_usb = 1;
static int  g_wifi_paused    = 0;
static char g_capture_cfg[128] = "auto";

/* Config & Radio worker state */
static pthread_mutex_t g_conf_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_radio_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_radio_cv = PTHREAD_COND_INITIALIZER;
static int g_radio_desired_pause = 0;
static int g_radio_dirty = 0;
static int g_radio_want_status = 0;

/* USB FunctionFS state (lock order: g_ep1_write_lock -> g_ep2_lock -> g_usb_lock) */
static pthread_mutex_t g_ep1_write_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_ep2_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_usb_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_ep0_fd = -1;
static int g_ep1_fd = -1; /* Bulk IN  (device -> host audio/rsp) */
static int g_ep2_fd = -1; /* Bulk OUT (host -> device LEDs/cmd) */
static volatile int g_usb_active = 0;

/* Shared UDP fallback state for control replies */
static pthread_mutex_t g_ctl_addr_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_ctl_udp_sock = -1;
static struct sockaddr_in g_ctl_cc_addr;
static int g_ctl_have_udp = 0;

/* LED state */
static pthread_mutex_t g_led_lock = PTHREAD_MUTEX_INITIALIZER;
static uint8_t  g_led_rgb[MAX_LEDS * 3];
static uint8_t  g_host_brightness = 255;
static uint64_t g_last_led_pkt_ms = 0;

/* Audio energy for standalone LED fallback (protected by g_audio_state_lock to avoid 64-bit torn reads on ARMv6) */
static pthread_mutex_t g_audio_state_lock = PTHREAD_MUTEX_INITIALIZER;
static float    g_audio_energy = 0.0f;
static uint64_t g_last_audio_ms = 0;
static int      g_signal_present = 0;

static atomic_int g_status_busy = 0;

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static void on_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static void load_config(void) {
    FILE *f = fopen(CONF_PATH, "r");
    if (!f) return;
    char line[256];
    while (fgets(line, sizeof(line), f)) {
        char *eq = strchr(line, '=');
        if (!eq || line[0] == '#') continue;
        *eq = '\0';
        char *k = line;
        char *v = eq + 1;
        size_t len = strlen(v);
        while (len > 0 && (v[len - 1] == '\n' || v[len - 1] == '\r' || v[len - 1] == ' ')) {
            v[--len] = '\0';
        }
        if (strcmp(k, "LED_COUNT") == 0) {
            int n = atoi(v);
            if (n >= 1 && n <= MAX_LEDS) g_led_count = n;
        } else if (strcmp(k, "LED_BRIGHTNESS") == 0) {
            int b = atoi(v);
            if (b >= 0 && b <= 255) g_led_brightness = b;
        } else if (strcmp(k, "LED_MODE") == 0) {
            int m = atoi(v);
            if (m >= 0 && m <= 2) g_led_mode = m;
        } else if (strcmp(k, "CHROMECAST_IP") == 0) {
            snprintf(g_chromecast_ip, sizeof(g_chromecast_ip), "%s", v);
        } else if (strcmp(k, "UDP_PORT") == 0) {
            int p = atoi(v);
            if (p > 0 && p < 65536) g_udp_port = p;
        } else if (strcmp(k, "LED_UDP_PORT") == 0) {
            int p = atoi(v);
            if (p > 0 && p < 65536) g_led_udp_port = p;
        } else if (strcmp(k, "UDP_MIRROR") == 0) {
            g_udp_mirror = atoi(v);
        } else if (strcmp(k, "WIFI_PAUSE_ON_USB_AUDIO") == 0) {
            g_wifi_pause_on_usb = atoi(v);
        } else if (strcmp(k, "CAPTURE_PCM") == 0) {
            snprintf(g_capture_cfg, sizeof(g_capture_cfg), "%s", v);
        }
    }
    fclose(f);
}

/* --- FunctionFS Descriptors --- */
struct ffs_descs {
    struct usb_functionfs_descs_head_v2 header;
    uint32_t fs_count;
    uint32_t hs_count;
    struct {
        struct usb_interface_descriptor intf;
        struct usb_endpoint_descriptor_no_audio ep_in;
        struct usb_endpoint_descriptor_no_audio ep_out;
    } __attribute__((packed)) fs_descs, hs_descs;
} __attribute__((packed));

struct ffs_strings {
    struct usb_functionfs_strings_head header;
    struct {
        uint16_t code;
        char str1[12];
    } __attribute__((packed)) lang0;
} __attribute__((packed));

static int init_functionfs(void) {
    struct ffs_descs descs;
    struct ffs_strings strings;
    memset(&descs, 0, sizeof(descs));
    memset(&strings, 0, sizeof(strings));

    strings.header.magic = htole32(FUNCTIONFS_STRINGS_MAGIC);
    strings.header.length = htole32(sizeof(strings));
    strings.header.str_count = htole32(1);
    strings.header.lang_count = htole32(1);
    strings.lang0.code = htole16(0x0409);
    memcpy(strings.lang0.str1, "VinylBridge", 12);

    descs.header.magic = htole32(FUNCTIONFS_DESCRIPTORS_MAGIC_V2);
    descs.header.length = htole32(sizeof(descs));
    descs.header.flags = htole32(FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC);
    descs.fs_count = htole32(3);
    descs.hs_count = htole32(3);

    descs.fs_descs.intf.bLength = sizeof(descs.fs_descs.intf);
    descs.fs_descs.intf.bDescriptorType = USB_DT_INTERFACE;
    descs.fs_descs.intf.bInterfaceNumber = 0;
    descs.fs_descs.intf.bNumEndpoints = 2;
    descs.fs_descs.intf.bInterfaceClass = USB_CLASS_VENDOR_SPEC;
    descs.fs_descs.intf.bInterfaceSubClass = 0x00;
    descs.fs_descs.intf.bInterfaceProtocol = 0x00;
    descs.fs_descs.intf.iInterface = 1;

    descs.fs_descs.ep_in.bLength = sizeof(descs.fs_descs.ep_in);
    descs.fs_descs.ep_in.bDescriptorType = USB_DT_ENDPOINT;
    descs.fs_descs.ep_in.bEndpointAddress = 1 | USB_DIR_IN;
    descs.fs_descs.ep_in.bmAttributes = USB_ENDPOINT_XFER_BULK;
    descs.fs_descs.ep_in.wMaxPacketSize = htole16(64);

    descs.fs_descs.ep_out.bLength = sizeof(descs.fs_descs.ep_out);
    descs.fs_descs.ep_out.bDescriptorType = USB_DT_ENDPOINT;
    descs.fs_descs.ep_out.bEndpointAddress = 2 | USB_DIR_OUT;
    descs.fs_descs.ep_out.bmAttributes = USB_ENDPOINT_XFER_BULK;
    descs.fs_descs.ep_out.wMaxPacketSize = htole16(64);

    descs.hs_descs = descs.fs_descs;
    descs.hs_descs.ep_in.wMaxPacketSize = htole16(512);
    descs.hs_descs.ep_out.wMaxPacketSize = htole16(512);

    g_ep0_fd = open(FFS_DIR "/ep0", O_RDWR);
    if (g_ep0_fd < 0) {
        fprintf(stderr, "[ffs] open ep0 failed: %s (running UDP-only)\n", strerror(errno));
        return -1;
    }
    if (write(g_ep0_fd, &descs, sizeof(descs)) < 0) {
        fprintf(stderr, "[ffs] write descriptors failed: %s\n", strerror(errno));
        close(g_ep0_fd);
        g_ep0_fd = -1;
        return -1;
    }
    if (write(g_ep0_fd, &strings, sizeof(strings)) < 0) {
        fprintf(stderr, "[ffs] write strings failed: %s\n", strerror(errno));
        close(g_ep0_fd);
        g_ep0_fd = -1;
        return -1;
    }
    fprintf(stderr, "[ffs] descriptors & strings registered at %s\n", FFS_DIR);
    return 0;
}

static void dispatch_status_async(void);

static void request_wifi_paused(int pause, int send_status) {
    pthread_mutex_lock(&g_radio_lock);
    if (pause != g_radio_desired_pause || g_radio_desired_pause != g_wifi_paused || send_status) {
        g_radio_desired_pause = pause;
        g_radio_dirty = 1;
        if (send_status) g_radio_want_status = 1;
        pthread_cond_signal(&g_radio_cv);
    }
    pthread_mutex_unlock(&g_radio_lock);
}

static void *radio_worker_thread(void *arg) {
    (void)arg;
    while (g_running) {
        int target = -1;
        int want_status = 0;
        pthread_mutex_lock(&g_radio_lock);
        while (g_running && !g_radio_dirty) {
            struct timespec ts;
            clock_gettime(CLOCK_REALTIME, &ts);
            ts.tv_sec += 1;
            pthread_cond_timedwait(&g_radio_cv, &g_radio_lock, &ts);
        }
        if (g_running && g_radio_dirty) {
            g_radio_dirty = 0;
            want_status = g_radio_want_status;
            g_radio_want_status = 0;
            if (g_radio_desired_pause != g_wifi_paused) {
                target = g_radio_desired_pause;
                g_wifi_paused = target;
            }
        }
        pthread_mutex_unlock(&g_radio_lock);
        if (target >= 0) {
            int rc = system(target ? "rfkill block wifi 2>/dev/null" : "rfkill unblock wifi 2>/dev/null");
            (void)rc;
            fprintf(stderr, "%s\n", target
                ? "[radio] Wi-Fi paused for exclusive BT A2DP over USB"
                : "[radio] Wi-Fi resumed");
            if (want_status) {
                usleep(180000);
                dispatch_status_async();
            }
        } else if (want_status) {
            dispatch_status_async();
        }
    }
    return NULL;
}

static void persist_conf_int(const char *key, int val) {
    char prefix[64];
    int plen = snprintf(prefix, sizeof(prefix), "%s=", key);
    if (plen <= 0 || (size_t)plen >= sizeof(prefix)) return;

    pthread_mutex_lock(&g_conf_lock);
    FILE *in = fopen(CONF_PATH, "r");
    char lines[256][256];
    int n = 0;
    int replaced = 0;
    if (in) {
        while (n < 255 && fgets(lines[n], sizeof(lines[n]), in)) {
            if (strncmp(lines[n], prefix, (size_t)plen) == 0) {
                snprintf(lines[n], sizeof(lines[n]), "%s=%d\n", key, val);
                replaced = 1;
            }
            n++;
        }
        fclose(in);
    }
    if (!replaced && n < 256) {
        snprintf(lines[n++], sizeof(lines[n]), "%s=%d\n", key, val);
    }
    const char *tmp_path = CONF_PATH ".tmp";
    FILE *out = fopen(tmp_path, "w");
    if (out) {
        int ok = 1;
        for (int i = 0; i < n; i++) {
            if (fputs(lines[i], out) == EOF) { ok = 0; break; }
        }
        if (ok && fflush(out) == 0 && fsync(fileno(out)) == 0) {
            fclose(out);
            if (rename(tmp_path, CONF_PATH) != 0) {
                fprintf(stderr, "[conf] atomic rename failed: %s\n", strerror(errno));
                unlink(tmp_path);
            }
        } else {
            fclose(out);
            unlink(tmp_path);
        }
    }
    pthread_mutex_unlock(&g_conf_lock);
}

static void persist_wifi_mode(int mode) {
    pthread_mutex_lock(&g_radio_lock);
    g_wifi_pause_on_usb = mode;
    pthread_mutex_unlock(&g_radio_lock);
    persist_conf_int("WIFI_PAUSE_ON_USB_AUDIO", mode);
}

static void json_escape(const char *src, char *dst, size_t dst_sz) {
    size_t j = 0;
    for (size_t i = 0; src[i] && j + 3 < dst_sz; i++) {
        unsigned char c = (unsigned char)src[i];
        if (c == '"' || c == '\\') {
            dst[j++] = '\\';
            dst[j++] = (char)c;
        } else if (c >= 0x20) {
            dst[j++] = (char)c;
        }
    }
    dst[j] = '\0';
}

static int valid_mac(const char *mac) {
    if (!mac || strlen(mac) != 17) return 0;
    for (int i = 0; i < 17; i++) {
        if ((i % 3) == 2) {
            if (mac[i] != ':') return 0;
        } else {
            char c = mac[i];
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')))
                return 0;
        }
    }
    return 1;
}

static void send_usb_rsp(const char *json) {
    uint8_t pkt[3600];
    size_t jlen = strlen(json);
    if (jlen > sizeof(pkt) - 4) jlen = sizeof(pkt) - 4;
    memcpy(pkt, "RSP1", 4);
    memcpy(pkt + 4, json, jlen);
    size_t total = 4 + jlen;

    if (g_usb_active) {
        pthread_mutex_lock(&g_ep1_write_lock);
        pthread_mutex_lock(&g_usb_lock);
        int fd = g_ep1_fd;
        pthread_mutex_unlock(&g_usb_lock);
        if (fd >= 0) {
            ssize_t w = write(fd, pkt, total);
            if (w < 0 && errno == EAGAIN) {
                usleep(2000);
                (void)write(fd, pkt, total);
            }
        }
        pthread_mutex_unlock(&g_ep1_write_lock);
    } else if (g_ctl_udp_sock >= 0) {
        struct sockaddr_in dst;
        int have = 0;
        pthread_mutex_lock(&g_ctl_addr_lock);
        if (g_ctl_have_udp) {
            dst = g_ctl_cc_addr;
            have = 1;
        }
        pthread_mutex_unlock(&g_ctl_addr_lock);
        if (have) {
            dst.sin_port = htons((uint16_t)g_udp_port);
            (void)sendto(g_ctl_udp_sock, pkt, total, 0, (struct sockaddr *)&dst, sizeof(dst));
        }
    }
}

static int read_cmd_line(const char *cmd, char *out, size_t out_sz) {
    out[0] = '\0';
    FILE *fp = popen(cmd, "r");
    if (!fp) return -1;
    if (fgets(out, (int)out_sz, fp)) {
        size_t l = strlen(out);
        while (l > 0 && (out[l - 1] == '\n' || out[l - 1] == '\r' || out[l - 1] == ' ')) {
            out[--l] = '\0';
        }
    }
    pclose(fp);
    return 0;
}

static void send_status_rsp(void) {
    char oper[32] = "down";
    read_cmd_line("cat /sys/class/net/wlan0/operstate 2>/dev/null", oper, sizeof(oper));
    int wifi_up = (strcmp(oper, "up") == 0);

    char ip[64] = "";
    if (wifi_up) {
        read_cmd_line("hostname -I 2>/dev/null | awk '{print $1}'", ip, sizeof(ip));
    }

    int paired_count = 0;
    char bt_mac[32] = "";
    char bt_name[96] = "";
    int bt_connected = 0;

    FILE *fp = popen("bluetoothctl devices Paired 2>/dev/null", "r");
    if (fp) {
        char line[256];
        while (fgets(line, sizeof(line), fp)) {
            if (strncmp(line, "Device ", 7) == 0) paired_count++;
        }
        pclose(fp);
    }
    fp = popen("bluetoothctl devices Connected 2>/dev/null", "r");
    if (fp) {
        char line[256];
        if (fgets(line, sizeof(line), fp)) {
            size_t l = strlen(line);
            while (l > 0 && (line[l - 1] == '\n' || line[l - 1] == '\r')) line[--l] = '\0';
            if (strncmp(line, "Device ", 7) == 0 && strlen(line) >= 24) {
                snprintf(bt_mac, sizeof(bt_mac), "%.17s", line + 7);
                if (strlen(line) > 25) snprintf(bt_name, sizeof(bt_name), "%.95s", line + 25);
                bt_connected = valid_mac(bt_mac);
            }
        }
        pclose(fp);
    }

    int rssi = 0, lq = 0;
    if (bt_connected) {
        char tmp[128], cmd[96];
        snprintf(cmd, sizeof(cmd), "hcitool rssi %s 2>/dev/null", bt_mac);
        if (read_cmd_line(cmd, tmp, sizeof(tmp)) == 0) (void)sscanf(tmp, "RSSI return value: %d", &rssi);
        snprintf(cmd, sizeof(cmd), "hcitool lq %s 2>/dev/null", bt_mac);
        if (read_cmd_line(cmd, tmp, sizeof(tmp)) == 0) (void)sscanf(tmp, "Link quality: %d", &lq);
    }

    pthread_mutex_lock(&g_radio_lock);
    int w_cfg = g_wifi_pause_on_usb;
    pthread_mutex_unlock(&g_radio_lock);
    const char *wmode = (w_cfg == 0) ? "on" : ((w_cfg == 2) ? "off" : "auto");
    char esc_ip[96], esc_name[192];
    json_escape(ip, esc_ip, sizeof(esc_ip));
    json_escape(bt_name, esc_name, sizeof(esc_name));

    pthread_mutex_lock(&g_led_lock);
    int led_count = g_led_count;
    int led_bright = g_led_brightness;
    int led_mode = g_led_mode;
    pthread_mutex_unlock(&g_led_lock);

    char json[640];
    snprintf(json, sizeof(json),
             "{\"type\":\"status\",\"wifi_mode\":\"%s\",\"wifi_up\":%s,\"ip\":\"%s\","
             "\"paired_count\":%d,\"bt_connected\":%s,\"bt_mac\":\"%s\",\"bt_name\":\"%s\","
             "\"bt_rssi\":%d,\"bt_lq\":%d,\"led_count\":%d,\"led_brightness\":%d,\"led_mode\":%d}",
             wmode, wifi_up ? "true" : "false", esc_ip,
             paired_count, bt_connected ? "true" : "false", bt_mac, esc_name,
             rssi, lq, led_count, led_bright, led_mode);
    send_usb_rsp(json);
}

static int is_bt_device_connected(const char *mac) {
    char conn_chk[512] = "";
    FILE *fp = popen("bluetoothctl devices Connected 2>/dev/null", "r");
    if (!fp) return 0;
    size_t r = fread(conn_chk, 1, sizeof(conn_chk) - 1, fp);
    conn_chk[r] = '\0';
    pclose(fp);
    return (mac && mac[0]) ? (strstr(conn_chk, mac) != NULL) : (strstr(conn_chk, "Device ") != NULL);
}

static atomic_int g_bt_scan_busy = 0;

static void *bt_scan_worker(void *arg) {
    (void)arg;
    send_usb_rsp("{\"type\":\"scan\",\"scanning\":true,\"devices\":[]}");
    (void)system("bluetoothctl power on >/dev/null 2>&1");
    (void)system("bluetoothctl pairable on >/dev/null 2>&1");
    if (!is_bt_device_connected("")) {
        (void)system("bluetoothctl discoverable on >/dev/null 2>&1");
    }
    (void)system("bluetoothctl --timeout 6 scan on >/dev/null 2>&1");

    char paired_buf[2048] = "";
    char conn_buf[512] = "";
    FILE *fp = popen("bluetoothctl devices Paired 2>/dev/null", "r");
    if (fp) {
        size_t r = fread(paired_buf, 1, sizeof(paired_buf) - 1, fp);
        paired_buf[r] = '\0';
        pclose(fp);
    }
    fp = popen("bluetoothctl devices Connected 2>/dev/null", "r");
    if (fp) {
        size_t r = fread(conn_buf, 1, sizeof(conn_buf) - 1, fp);
        conn_buf[r] = '\0';
        pclose(fp);
    }

    char json[3400];
    size_t pos = (size_t)snprintf(json, sizeof(json), "{\"type\":\"scan\",\"scanning\":false,\"devices\":[");
    int first = 1;
    fp = popen("bluetoothctl devices 2>/dev/null", "r");
    if (fp) {
        char line[256];
        while (fgets(line, sizeof(line), fp)) {
            size_t l = strlen(line);
            while (l > 0 && (line[l - 1] == '\n' || line[l - 1] == '\r')) line[--l] = '\0';
            if (strncmp(line, "Device ", 7) != 0 || strlen(line) < 24) continue;
            char mac[18];
            snprintf(mac, sizeof(mac), "%.17s", line + 7);
            if (!valid_mac(mac)) continue;
            const char *raw_name = (strlen(line) > 25) ? (line + 25) : mac;
            /* Skip unnamed raw MAC clones when lots of BLE noise exists unless paired */
            int is_paired = (strstr(paired_buf, mac) != NULL);
            int is_conn = (strstr(conn_buf, mac) != NULL);
            char clean_check[18];
            snprintf(clean_check, sizeof(clean_check), "%.17s", mac);
            for (int k = 0; clean_check[k]; k++) if (clean_check[k] == ':') clean_check[k] = '-';
            if (!is_paired && strcmp(raw_name, clean_check) == 0) continue;

            char esc_name[160];
            json_escape(raw_name, esc_name, sizeof(esc_name));
            char item[240];
            int ilen = snprintf(item, sizeof(item),
                                "%s{\"mac\":\"%s\",\"name\":\"%s\",\"paired\":%s,\"connected\":%s}",
                                first ? "" : ",", mac, esc_name,
                                is_paired ? "true" : "false", is_conn ? "true" : "false");
            if (ilen > 0 && pos + (size_t)ilen + 8 < sizeof(json)) {
                memcpy(json + pos, item, (size_t)ilen);
                pos += (size_t)ilen;
                first = 0;
            }
        }
        pclose(fp);
    }
    snprintf(json + pos, sizeof(json) - pos, "]}");
    send_usb_rsp(json);
    atomic_store(&g_bt_scan_busy, 0);
    return NULL;
}

static void *bt_pair_worker(void *arg) {
    char *mac = (char *)arg;
    char cmd[128];
    char conn_out[512] = "";
    send_usb_rsp("{\"type\":\"pair\",\"state\":\"pairing\"}");
    (void)system("bluetoothctl power on >/dev/null 2>&1");
    snprintf(cmd, sizeof(cmd), "bluetoothctl trust %s >/dev/null 2>&1", mac);
    (void)system(cmd);
    snprintf(cmd, sizeof(cmd), "bluetoothctl pair %s >/dev/null 2>&1", mac);
    (void)system(cmd);
    snprintf(cmd, sizeof(cmd), "bluetoothctl connect %s 2>&1", mac);
    FILE *cp = popen(cmd, "r");
    int rc = -1;
    if (cp) {
        size_t r = fread(conn_out, 1, sizeof(conn_out) - 1, cp);
        conn_out[r] = '\0';
        rc = pclose(cp);
    }

    int ok = (rc == 0) || is_bt_device_connected(mac);
    if (!ok) {
        /* Recover from stale link key / br-connection-key-missing by cleanly re-pairing once */
        fprintf(stderr, "[bt] initial connect failed (%s); resetting bond for %s\n",
                strstr(conn_out, "key-missing") ? "key-missing" : "retry", mac);
        snprintf(cmd, sizeof(cmd), "bluetoothctl remove %s >/dev/null 2>&1", mac);
        (void)system(cmd);
        (void)system("bluetoothctl pairable on >/dev/null 2>&1");
        (void)system("bluetoothctl discoverable on >/dev/null 2>&1");
        (void)system("bluetoothctl --timeout 4 scan on >/dev/null 2>&1");
        snprintf(cmd, sizeof(cmd), "bluetoothctl pair %s >/dev/null 2>&1", mac);
        (void)system(cmd);
        snprintf(cmd, sizeof(cmd), "bluetoothctl trust %s >/dev/null 2>&1", mac);
        (void)system(cmd);
        snprintf(cmd, sizeof(cmd), "bluetoothctl connect %s >/dev/null 2>&1", mac);
        rc = system(cmd);
        ok = (rc == 0) || is_bt_device_connected(mac);
    }

    if (ok) {
        (void)system("bluetoothctl discoverable off >/dev/null 2>&1");
    } else {
        (void)system("bluetoothctl pairable on >/dev/null 2>&1");
        (void)system("bluetoothctl discoverable on >/dev/null 2>&1");
    }

    char json[128];
    snprintf(json, sizeof(json), "{\"type\":\"pair\",\"mac\":\"%s\",\"ok\":%s}", mac, ok ? "true" : "false");
    send_usb_rsp(json);
    send_status_rsp();
    free(mac);
    return NULL;
}

static void *status_worker(void *arg) {
    (void)arg;
    send_status_rsp();
    atomic_store(&g_status_busy, 0);
    return NULL;
}

static void dispatch_status_async(void) {
    if (!atomic_exchange(&g_status_busy, 1)) {
        pthread_t th;
        if (pthread_create(&th, NULL, status_worker, NULL) == 0) pthread_detach(th);
        else atomic_store(&g_status_busy, 0);
    }
}

static void *bt_forget_worker(void *arg) {
    char *mac = (char *)arg;
    char rmcmd[96];
    snprintf(rmcmd, sizeof(rmcmd), "bluetoothctl remove %s >/dev/null 2>&1", mac);
    (void)system(rmcmd);
    (void)system("bluetoothctl pairable on >/dev/null 2>&1");
    (void)system("bluetoothctl discoverable on >/dev/null 2>&1");
    send_status_rsp();
    free(mac);
    return NULL;
}

static void handle_control_packet(const uint8_t *buf, ssize_t len) {
    if (len < 5 || len >= 256 || memcmp(buf, "CMD1", 4) != 0) return;
    char cmd[256];
    size_t clen = (size_t)(len - 4);
    memcpy(cmd, buf + 4, clen);
    cmd[clen] = '\0';
    while (clen > 0 && (cmd[clen - 1] == '\n' || cmd[clen - 1] == '\r' || cmd[clen - 1] == ' ')) {
        cmd[--clen] = '\0';
    }
    fprintf(stderr, "[ctl] cmd=%s\n", cmd);

    if (strcmp(cmd, "STATUS") == 0) {
        dispatch_status_async();
    } else if (strcmp(cmd, "WIFI:ON") == 0) {
        persist_wifi_mode(0);
        request_wifi_paused(0, 1);
    } else if (strcmp(cmd, "WIFI:AUTO") == 0) {
        persist_wifi_mode(1);
        pthread_mutex_lock(&g_audio_state_lock);
        int sig = g_signal_present;
        pthread_mutex_unlock(&g_audio_state_lock);
        if (g_usb_active && sig) request_wifi_paused(1, 1);
        else request_wifi_paused(0, 1);
    } else if (strcmp(cmd, "WIFI:OFF") == 0) {
        persist_wifi_mode(2);
        request_wifi_paused(1, 1);
    } else if (strcmp(cmd, "BT_SCAN") == 0) {
        if (!atomic_exchange(&g_bt_scan_busy, 1)) {
            pthread_t th;
            if (pthread_create(&th, NULL, bt_scan_worker, NULL) == 0) pthread_detach(th);
            else atomic_store(&g_bt_scan_busy, 0);
        }
    } else if (strncmp(cmd, "BT_PAIR:", 8) == 0) {
        const char *mac = cmd + 8;
        if (valid_mac(mac)) {
            char *arg = strdup(mac);
            if (arg) {
                pthread_t th;
                if (pthread_create(&th, NULL, bt_pair_worker, arg) == 0) pthread_detach(th);
                else free(arg);
            }
        }
    } else if (strncmp(cmd, "BT_FORGET:", 10) == 0) {
        const char *mac = cmd + 10;
        if (valid_mac(mac)) {
            char *arg = strdup(mac);
            if (arg) {
                pthread_t th;
                if (pthread_create(&th, NULL, bt_forget_worker, arg) == 0) pthread_detach(th);
                else free(arg);
            }
        }
    } else if (strncmp(cmd, "LED_CFG:", 8) == 0) {
        int cnt = 0, br = 0, md = 0;
        if (sscanf(cmd + 8, "%d:%d:%d", &cnt, &br, &md) == 3) {
            if (cnt < 1) cnt = 1;
            if (cnt > MAX_LEDS) cnt = MAX_LEDS;
            if (br < 0) br = 0;
            if (br > 255) br = 255;
            if (md < 0) md = 0;
            if (md > 2) md = 2;
            pthread_mutex_lock(&g_led_lock);
            g_led_count = cnt;
            g_led_brightness = br;
            g_led_mode = md;
            pthread_mutex_unlock(&g_led_lock);
            persist_conf_int("LED_COUNT", cnt);
            persist_conf_int("LED_BRIGHTNESS", br);
            persist_conf_int("LED_MODE", md);
            dispatch_status_async();
        }
    }
}

static void handle_led_packet(const uint8_t *buf, ssize_t len) {
    if (len >= 5 && memcmp(buf, "CMD1", 4) == 0) {
        handle_control_packet(buf, len);
        return;
    }
    if (len < 8 || memcmp(buf, "LED1", 4) != 0) return;
    uint8_t bright = buf[5];
    uint16_t count = (uint16_t)buf[6] | ((uint16_t)buf[7] << 8);
    if (count > MAX_LEDS) count = MAX_LEDS;
    if (len < (ssize_t)(8 + count * 3)) return;

    pthread_mutex_lock(&g_led_lock);
    g_host_brightness = bright;
    memcpy(g_led_rgb, buf + 8, count * 3);
    if (count < g_led_count) {
        memset(g_led_rgb + count * 3, 0, (g_led_count - count) * 3);
    }
    g_last_led_pkt_ms = now_ms();
    pthread_mutex_unlock(&g_led_lock);
}

static void *usb_ep2_reader_thread(void *arg) {
    (void)arg;
    uint8_t buf[1024];
    while (g_running) {
        if (!g_usb_active) {
            usleep(50000);
            continue;
        }
        int fd = -1;
        pthread_mutex_lock(&g_ep2_lock);
        fd = g_ep2_fd;
        if (fd < 0) {
            pthread_mutex_unlock(&g_ep2_lock);
            usleep(50000);
            continue;
        }
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, 100);
        ssize_t n = 0;
        if (pr > 0 && (pfd.revents & POLLIN)) {
            n = read(fd, buf, sizeof(buf));
        }
        pthread_mutex_unlock(&g_ep2_lock);

        if (n > 0) {
            handle_led_packet(buf, n);
        } else if (n < 0 && errno != EAGAIN && errno != EINTR) {
            usleep(20000);
        }
    }
    return NULL;
}

static void *usb_ep0_thread(void *arg) {
    (void)arg;
    if (g_ep0_fd < 0) return NULL;

    struct usb_functionfs_event ev;
    while (g_running) {
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(g_ep0_fd, &rfds);
        struct timeval tv = { .tv_sec = 0, .tv_usec = 250000 };
        int r = select(g_ep0_fd + 1, &rfds, NULL, NULL, &tv);
        if (r <= 0) continue;

        ssize_t n = read(g_ep0_fd, &ev, sizeof(ev));
        if (n != sizeof(ev)) continue;

        switch (ev.type) {
        case FUNCTIONFS_ENABLE:
            pthread_mutex_lock(&g_ep1_write_lock);
            pthread_mutex_lock(&g_ep2_lock);
            pthread_mutex_lock(&g_usb_lock);
            if (g_ep1_fd < 0) g_ep1_fd = open(FFS_DIR "/ep1", O_WRONLY | O_NONBLOCK);
            if (g_ep2_fd < 0) g_ep2_fd = open(FFS_DIR "/ep2", O_RDONLY | O_NONBLOCK);
            g_usb_active = (g_ep1_fd >= 0);
            pthread_mutex_unlock(&g_usb_lock);
            pthread_mutex_unlock(&g_ep2_lock);
            pthread_mutex_unlock(&g_ep1_write_lock);
            fprintf(stderr, "[ffs] USB host enabled (ep1=%d ep2=%d)\n", g_ep1_fd, g_ep2_fd);
            break;
        case FUNCTIONFS_DISABLE:
        case FUNCTIONFS_UNBIND:
            pthread_mutex_lock(&g_ep1_write_lock);
            pthread_mutex_lock(&g_ep2_lock);
            pthread_mutex_lock(&g_usb_lock);
            g_usb_active = 0;
            if (g_ep1_fd >= 0) { close(g_ep1_fd); g_ep1_fd = -1; }
            if (g_ep2_fd >= 0) { close(g_ep2_fd); g_ep2_fd = -1; }
            pthread_mutex_unlock(&g_usb_lock);
            pthread_mutex_unlock(&g_ep2_lock);
            pthread_mutex_unlock(&g_ep1_write_lock);
            fprintf(stderr, "[ffs] USB host disabled\n");
            break;
        case FUNCTIONFS_SETUP:
            /* Acknowledge unexpected class/vendor control transfers cleanly */
            if ((ev.u.setup.bRequestType & USB_DIR_IN) == 0) {
                (void)read(g_ep0_fd, NULL, 0);
            } else {
                (void)write(g_ep0_fd, NULL, 0);
            }
            break;
        default:
            break;
        }
    }
    return NULL;
}

static void *led_udp_thread(void *arg) {
    (void)arg;
    int sock = socket(AF_INET, SOCK_DGRAM, 0);
    if (sock < 0) return NULL;
    int yes = 1;
    setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));

    struct sockaddr_in addr = {
        .sin_family = AF_INET,
        .sin_addr.s_addr = htonl(INADDR_ANY),
        .sin_port = htons((uint16_t)g_led_udp_port),
    };
    if (bind(sock, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        fprintf(stderr, "[led-udp] bind :%d failed: %s\n", g_led_udp_port, strerror(errno));
        close(sock);
        return NULL;
    }

    uint8_t buf[1024];
    while (g_running) {
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(sock, &rfds);
        struct timeval tv = { .tv_sec = 0, .tv_usec = 250000 };
        if (select(sock + 1, &rfds, NULL, NULL, &tv) <= 0) continue;
        struct sockaddr_in peer;
        socklen_t plen = sizeof(peer);
        ssize_t n = recvfrom(sock, buf, sizeof(buf), 0, (struct sockaddr *)&peer, &plen);
        if (n > 0) {
            if (g_chromecast_ip[0] == '\0') {
                pthread_mutex_lock(&g_ctl_addr_lock);
                memset(&g_ctl_cc_addr, 0, sizeof(g_ctl_cc_addr));
                g_ctl_cc_addr.sin_family = AF_INET;
                g_ctl_cc_addr.sin_addr = peer.sin_addr;
                g_ctl_have_udp = 1;
                pthread_mutex_unlock(&g_ctl_addr_lock);
            }
            handle_led_packet(buf, n);
        }
    }
    close(sock);
    return NULL;
}

/* --- WS2812B SPI0 Output Thread --- */
static void build_spi_lut(uint8_t lut[256][3]) {
    for (int v = 0; v < 256; v++) {
        uint32_t out = 0;
        for (int b = 7; b >= 0; b--) {
            uint32_t code = (v & (1 << b)) ? 0x6U : 0x4U; /* 1->110, 0->100 */
            out = (out << 3) | code;
        }
        lut[v][0] = (uint8_t)((out >> 16) & 0xFF);
        lut[v][1] = (uint8_t)((out >> 8) & 0xFF);
        lut[v][2] = (uint8_t)(out & 0xFF);
    }
}

static void hsv_to_rgb(float h, float s, float v, uint8_t *r, uint8_t *g, uint8_t *b) {
    h = fmodf(h, 1.0f);
    if (h < 0.0f) h += 1.0f;
    int i = (int)(h * 6.0f);
    float f = h * 6.0f - (float)i;
    float p = v * (1.0f - s);
    float q = v * (1.0f - f * s);
    float t = v * (1.0f - (1.0f - f) * s);
    float rf = 0, gf = 0, bf = 0;
    switch (i % 6) {
        case 0: rf = v; gf = t; bf = p; break;
        case 1: rf = q; gf = v; bf = p; break;
        case 2: rf = p; gf = v; bf = t; break;
        case 3: rf = p; gf = q; bf = v; break;
        case 4: rf = t; gf = p; bf = v; break;
        case 5: rf = v; gf = p; bf = q; break;
    }
    *r = (uint8_t)(rf * 255.0f);
    *g = (uint8_t)(gf * 255.0f);
    *b = (uint8_t)(bf * 255.0f);
}

static void *led_spi_thread(void *arg) {
    (void)arg;
    int spi_fd = open(SPI_DEV, O_WRONLY);
    if (spi_fd < 0) {
        fprintf(stderr, "[led] open %s failed: %s (LEDs disabled)\n", SPI_DEV, strerror(errno));
        return NULL;
    }
    uint8_t mode = SPI_MODE_0;
    uint8_t bits = 8;
    uint32_t speed = SPI_HZ;
    ioctl(spi_fd, SPI_IOC_WR_MODE, &mode);
    ioctl(spi_fd, SPI_IOC_WR_BITS_PER_WORD, &bits);
    ioctl(spi_fd, SPI_IOC_WR_MAX_SPEED_HZ, &speed);

    uint8_t lut[256][3];
    build_spi_lut(lut);

    const size_t reset_bytes = 32;
    size_t max_tx_len = (size_t)MAX_LEDS * 9 + reset_bytes;
    uint8_t *tx = calloc(1, max_tx_len);
    uint8_t frame[MAX_LEDS * 3];
    int prev_led_count = g_led_count;

    float phase = 0.0f;
    while (g_running) {
        uint64_t now = now_ms();

        pthread_mutex_lock(&g_audio_state_lock);
        uint64_t last_aud = g_last_audio_ms;
        float aud_energy = g_audio_energy;
        int sig_present = g_signal_present;
        pthread_mutex_unlock(&g_audio_state_lock);
        uint64_t since_aud = (now >= last_aud) ? (now - last_aud) : 0;

        pthread_mutex_lock(&g_led_lock);
        uint64_t last_led = g_last_led_pkt_ms;
        uint64_t since_led = (now >= last_led) ? (now - last_led) : 0;
        int led_count = g_led_count;
        int led_bright = g_led_brightness;
        int led_mode = g_led_mode;
        int host_bright = (int)g_host_brightness;
        if (led_mode == 0 && since_led < 2500 && last_led > 0) {
            memcpy(frame, g_led_rgb, (size_t)led_count * 3);
        }
        pthread_mutex_unlock(&g_led_lock);

        int eff_bright = led_bright;
        if (led_mode == 2) {
            memset(frame, 0, (size_t)MAX_LEDS * 3);
        } else if (led_mode == 1) {
            phase += 0.025f;
            for (int i = 0; i < led_count; i++) {
                float pos = (float)i / (float)led_count;
                float shimmer = 0.72f + 0.28f * sinf(phase + pos * 6.283f);
                frame[i * 3 + 0] = (uint8_t)(255.0f * shimmer);
                frame[i * 3 + 1] = (uint8_t)((120.0f + 35.0f * sinf(phase * 0.7f + pos * 3.14f)) * shimmer);
                frame[i * 3 + 2] = (uint8_t)(28.0f * shimmer);
            }
        } else if (since_led < 2500 && last_led > 0) {
            eff_bright = (led_bright * host_bright) / 255;
        } else if (since_aud < 5000 && sig_present) {
            /* Standalone warm vinyl audio-reactive fallback */
            float e = aud_energy * 2.5f;
            if (e > 1.0f) e = 1.0f;
            phase += 0.015f + e * 0.04f;
            for (int i = 0; i < led_count; i++) {
                float pos = (float)i / (float)led_count;
                float hue = 0.85f + 0.25f * sinf(phase + pos * 6.283f);
                float val = 0.15f + 0.85f * e * (0.5f + 0.5f * cosf(pos * 12.56f - phase * 2.0f));
                hsv_to_rgb(hue, 0.9f, val, &frame[i * 3], &frame[i * 3 + 1], &frame[i * 3 + 2]);
            }
        } else {
            memset(frame, 0, (size_t)led_count * 3);
        }

        int clear_count = (prev_led_count > led_count) ? prev_led_count : led_count;
        if (clear_count > MAX_LEDS) clear_count = MAX_LEDS;
        for (int i = 0; i < led_count; i++) {
            uint8_t r = (uint8_t)((frame[i * 3] * eff_bright) / 255);
            uint8_t g = (uint8_t)((frame[i * 3 + 1] * eff_bright) / 255);
            uint8_t b = (uint8_t)((frame[i * 3 + 2] * eff_bright) / 255);
            size_t off = (size_t)i * 9;
            /* WS2812B order is GRB */
            memcpy(tx + off + 0, lut[g], 3);
            memcpy(tx + off + 3, lut[r], 3);
            memcpy(tx + off + 6, lut[b], 3);
        }
        for (int i = led_count; i < clear_count; i++) {
            size_t off = (size_t)i * 9;
            memcpy(tx + off + 0, lut[0], 3);
            memcpy(tx + off + 3, lut[0], 3);
            memcpy(tx + off + 6, lut[0], 3);
        }
        prev_led_count = led_count;
        size_t tx_len = (size_t)clear_count * 9 + reset_bytes;
        memset(tx + (size_t)clear_count * 9, 0, reset_bytes);
        (void)write(spi_fd, tx, tx_len);
        usleep(33000); /* ~30 fps */
    }

    /* Clear strip on exit */
    for (int i = 0; i < MAX_LEDS * 3; i++) {
        memcpy(tx + (size_t)i * 3, lut[0], 3);
    }
    memset(tx + (size_t)MAX_LEDS * 9, 0, reset_bytes);
    (void)write(spi_fd, tx, max_tx_len);
    free(tx);
    close(spi_fd);
    return NULL;
}

/* --- Discover BlueALSA A2DP Sink PCM --- */
static unsigned int query_bluealsa_rate(const char *pcm_path) {
    for (const char *p = pcm_path; *p; p++) {
        char c = *p;
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '/' || c == '_')) {
            return 44100;
        }
    }
    char cmd[320];
    snprintf(cmd, sizeof(cmd), "bluealsa-cli info %s 2>/dev/null", pcm_path);
    FILE *fp = popen(cmd, "r");
    if (!fp) return 44100;
    unsigned int rate = 44100;
    char line[256];
    while (fgets(line, sizeof(line), fp)) {
        unsigned int parsed = 0;
        if (sscanf(line, " Sampling: %u Hz", &parsed) == 1 && parsed >= 8000 && parsed <= 96000) {
            rate = parsed;
            break;
        }
    }
    pclose(fp);
    return rate;
}

static int find_capture_pcm(char *out, size_t out_sz, unsigned int *preferred_rate) {
    *preferred_rate = 44100;
    if (strcmp(g_capture_cfg, "auto") != 0) {
        snprintf(out, out_sz, "%s", g_capture_cfg);
        if (strncmp(out, "bluealsa:", 9) != 0) {
            *preferred_rate = 48000;
        }
        return 1;
    }
    FILE *fp = popen("bluealsa-cli list-pcms 2>/dev/null", "r");
    if (fp) {
        char line[256];
        while (fgets(line, sizeof(line), fp)) {
            size_t len = strlen(line);
            while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
                line[--len] = '\0';
            }
            char *dev = strstr(line, "/dev_");
            if (dev && strstr(line, "/a2dpsnk/source")) {
                char mac[18];
                if (sscanf(dev, "/dev_%17[0-9A-Fa-f_]", mac) == 1) {
                    for (int i = 0; mac[i]; i++) {
                        if (mac[i] == '_') mac[i] = ':';
                    }
                    *preferred_rate = query_bluealsa_rate(line);
                    snprintf(out, out_sz, "bluealsa:DEV=%s,PROFILE=a2dp", mac);
                    pclose(fp);
                    return 1;
                }
            }
        }
        pclose(fp);
    }
    /* Fallback to USB mic card 1 if present */
    if (access("/proc/asound/card1", F_OK) == 0) {
        snprintf(out, out_sz, "plughw:1,0");
        *preferred_rate = 48000;
        return 1;
    }
    return 0;
}

static snd_pcm_t *open_alsa_capture(const char *pcm_name, unsigned int preferred_rate, unsigned int *actual_rate) {
    snd_pcm_t *pcm = NULL;
    if (snd_pcm_open(&pcm, pcm_name, SND_PCM_STREAM_CAPTURE, 0) < 0) {
        return NULL;
    }
    snd_pcm_hw_params_t *hw = NULL;
    snd_pcm_hw_params_alloca(&hw);
    if (snd_pcm_hw_params_any(pcm, hw) < 0) goto fail;
    if (snd_pcm_hw_params_set_access(pcm, hw, SND_PCM_ACCESS_RW_INTERLEAVED) < 0) goto fail;
    if (snd_pcm_hw_params_set_format(pcm, hw, SND_PCM_FORMAT_S16_LE) < 0) goto fail;
    if (snd_pcm_hw_params_set_channels(pcm, hw, 2) < 0) goto fail;

    unsigned int rate = preferred_rate ? preferred_rate : 44100;
    if (snd_pcm_hw_params_set_rate_near(pcm, hw, &rate, 0) < 0) goto fail;
    snd_pcm_uframes_t period = 512;
    snd_pcm_hw_params_set_period_size_near(pcm, hw, &period, 0);
    snd_pcm_uframes_t bufsize = 16384;
    snd_pcm_hw_params_set_buffer_size_near(pcm, hw, &bufsize);

    if (snd_pcm_hw_params(pcm, hw) < 0) goto fail;
    snd_pcm_hw_params_get_rate(hw, &rate, 0);
    snd_pcm_hw_params_get_period_size(hw, &period, 0);
    snd_pcm_hw_params_get_buffer_size(hw, &bufsize);
    *actual_rate = rate;
    fprintf(stderr, "[audio] capturing %s @ %u Hz stereo (period=%lu buf=%lu)\n",
            pcm_name, rate, (unsigned long)period, (unsigned long)bufsize);
    return pcm;
fail:
    snd_pcm_close(pcm);
    return NULL;
}

int main(void) {
    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);

    load_config();
    memset(&g_ctl_cc_addr, 0, sizeof(g_ctl_cc_addr));
    g_ctl_cc_addr.sin_family = AF_INET;
    g_ctl_have_udp = (g_chromecast_ip[0] != '\0' &&
                      inet_pton(AF_INET, g_chromecast_ip, &g_ctl_cc_addr.sin_addr) == 1);
    if (g_wifi_pause_on_usb == 2) {
        g_radio_desired_pause = 1;
        g_wifi_paused = 1;
        (void)system("rfkill block wifi 2>/dev/null");
    } else {
        (void)system("rfkill unblock wifi 2>/dev/null");
        g_radio_desired_pause = 0;
        g_wifi_paused = 0;
    }
    init_functionfs();

    pthread_t t_ep0, t_ep2, t_led_udp, t_led_spi, t_radio;
    pthread_create(&t_radio, NULL, radio_worker_thread, NULL);
    if (g_ep0_fd >= 0) {
        pthread_create(&t_ep0, NULL, usb_ep0_thread, NULL);
        pthread_create(&t_ep2, NULL, usb_ep2_reader_thread, NULL);
    }
    pthread_create(&t_led_udp, NULL, led_udp_thread, NULL);
    pthread_create(&t_led_spi, NULL, led_spi_thread, NULL);

    int udp_sock = socket(AF_INET, SOCK_DGRAM, 0);
    g_ctl_udp_sock = udp_sock;
    struct sockaddr_in cc_addr;
    memset(&cc_addr, 0, sizeof(cc_addr));
    cc_addr.sin_family = AF_INET;
    cc_addr.sin_port = htons((uint16_t)g_udp_port);
    int have_udp_dst = (udp_sock >= 0 && g_chromecast_ip[0] != '\0' &&
                        inet_pton(AF_INET, g_chromecast_ip, &cc_addr.sin_addr) == 1);

    uint8_t pkt[12 + FRAMES_PER_PKT * 4];
    uint16_t seq = 0;
    uint64_t last_signal_ms = 0;

    while (g_running) {
        char pcm_name[128];
        unsigned int preferred_rate = 44100;
        if (!find_capture_pcm(pcm_name, sizeof(pcm_name), &preferred_rate)) {
            pthread_mutex_lock(&g_audio_state_lock);
            g_signal_present = 0;
            pthread_mutex_unlock(&g_audio_state_lock);
            pthread_mutex_lock(&g_radio_lock);
            int w_cfg = g_wifi_pause_on_usb;
            pthread_mutex_unlock(&g_radio_lock);
            if (w_cfg != 2) request_wifi_paused(0, 0);
            usleep(500000);
            continue;
        }
        int is_bt_pcm = (strncmp(pcm_name, "bluealsa:", 9) == 0);
        unsigned int rate = preferred_rate;
        snd_pcm_t *pcm = open_alsa_capture(pcm_name, preferred_rate, &rate);
        if (!pcm) {
            usleep(500000);
            continue;
        }

        while (g_running) {
            int16_t *samples = (int16_t *)(pkt + 12);
            snd_pcm_sframes_t got = snd_pcm_readi(pcm, samples, FRAMES_PER_PKT);
            if (got == -EPIPE) {
                fprintf(stderr, "[audio] xrun recovery\n");
                snd_pcm_prepare(pcm);
                continue;
            } else if (got < 0) {
                fprintf(stderr, "[audio] capture ended (%s)\n", snd_strerror((int)got));
                break;
            }
            if (got == 0) continue;

            float sum_sq = 0.0f;
            for (snd_pcm_sframes_t i = 0; i < got * 2; i++) {
                float s = (float)samples[i] * (1.0f / 32768.0f);
                sum_sq += s * s;
            }
            float rms = sqrtf(sum_sq / (float)(got * 2));
            int sig_now = (rms > 0.001f);
            uint64_t tnow = now_ms();
            pthread_mutex_lock(&g_audio_state_lock);
            g_audio_energy = rms;
            g_signal_present = sig_now;
            g_last_audio_ms = tnow;
            pthread_mutex_unlock(&g_audio_state_lock);
            if (sig_now) {
                last_signal_ms = tnow;
            }
            pthread_mutex_lock(&g_radio_lock);
            int w_cfg = g_wifi_pause_on_usb;
            int w_paused = g_wifi_paused;
            pthread_mutex_unlock(&g_radio_lock);
            if (is_bt_pcm) {
                if (w_cfg == 0) {
                    request_wifi_paused(0, 0);
                } else if (w_cfg == 2) {
                    request_wifi_paused(1, 0);
                } else if (w_cfg == 1 && g_usb_active && sig_now) {
                    request_wifi_paused(1, 0);
                } else if (w_paused && (!g_usb_active || (tnow - last_signal_ms > 20000ULL))) {
                    request_wifi_paused(0, 0);
                }
            } else if (w_cfg == 2) {
                request_wifi_paused(1, 0);
            } else {
                request_wifi_paused(0, 0);
            }

            pkt[0] = 'V'; pkt[1] = 'I'; pkt[2] = 'N'; pkt[3] = '1';
            pkt[4] = (uint8_t)(seq & 0xFF);
            pkt[5] = (uint8_t)((seq >> 8) & 0xFF);
            pkt[6] = (uint8_t)(rate & 0xFF);
            pkt[7] = (uint8_t)((rate >> 8) & 0xFF);
            pkt[8] = 2;
            pkt[9] = (uint8_t)(0x01 | (sig_now ? 0x02 : 0x00));
            pkt[10] = (uint8_t)(got & 0xFF);
            pkt[11] = (uint8_t)((got >> 8) & 0xFF);
            seq++;

            size_t total = (size_t)(12 + got * 4);
            int usb_active = g_usb_active;
            if (usb_active) {
                pthread_mutex_lock(&g_ep1_write_lock);
                pthread_mutex_lock(&g_usb_lock);
                int fd = g_ep1_fd;
                pthread_mutex_unlock(&g_usb_lock);
                if (fd >= 0) {
                    ssize_t w = write(fd, pkt, total);
                    if (w < 0 && errno == EAGAIN) {
                        usleep(1000);
                        (void)write(fd, pkt, total);
                    }
                }
                pthread_mutex_unlock(&g_ep1_write_lock);
            }
            if (have_udp_dst && (g_udp_mirror || !usb_active)) {
                (void)sendto(udp_sock, pkt, total, 0, (struct sockaddr *)&cc_addr, sizeof(cc_addr));
            }
        }
        snd_pcm_close(pcm);
        pthread_mutex_lock(&g_audio_state_lock);
        g_signal_present = 0;
        pthread_mutex_unlock(&g_audio_state_lock);
        pthread_mutex_lock(&g_radio_lock);
        int w_cfg_end = g_wifi_pause_on_usb;
        pthread_mutex_unlock(&g_radio_lock);
        if (w_cfg_end != 2) request_wifi_paused(0, 0);
    }

    pthread_cond_broadcast(&g_radio_cv);
    pthread_join(t_radio, NULL);
    pthread_mutex_lock(&g_radio_lock);
    int w_cfg_exit = g_wifi_pause_on_usb;
    pthread_mutex_unlock(&g_radio_lock);
    if (w_cfg_exit != 2) (void)system("rfkill unblock wifi 2>/dev/null");
    if (udp_sock >= 0) close(udp_sock);
    if (g_ep0_fd >= 0) {
        pthread_join(t_ep0, NULL);
        pthread_join(t_ep2, NULL);
        close(g_ep0_fd);
    }
    pthread_join(t_led_udp, NULL);
    pthread_join(t_led_spi, NULL);
    return 0;
}
