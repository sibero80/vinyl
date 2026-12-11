# Third-Party Components & Acknowledgments

## 1. libprojectM v4 (Optional Native MilkDrop Engine)
- **Upstream:** https://github.com/projectM-visualizer/projectm (commit `9e26f5b`, v4.2.x)
- **License:** GNU Lesser General Public License v2.1 (`LGPL-2.1`)
- **Integration:** Headers are included under `android-tv/app/src/main/cpp/third_party/projectm/include/` to keep the repository lightweight. Running `./scripts/build-projectm-android.sh` builds `libprojectM-4.so` dynamically from source and places it into `android-tv/app/src/main/jniLibs/<abi>/`. Under LGPL-2.1, end users may rebuild and replace `libprojectM-4.so` independently.

## 2. MilkDrop `.milk` Presets (`android-tv/app/src/main/assets/milkdrop/`)
- **Upstream:** https://github.com/projectM-visualizer/presets-cream-of-the-crop (curated subset)
- **License Notice:** Per the upstream `LICENSE.md`, classic MilkDrop presets were released freely into the community/public domain over two decades while individual preset authors retain original copyright claims. Contact upstream or open an issue if any preset should be removed.

## 3. Synced Lyrics & Song Identification
- **Synced Lyrics:** Powered by [LRCLIB](https://lrclib.net) (free, zero-API-key community LRC database).
- **Audio ID:** Uses Shazam v5 landmark fingerprinting compatible with open implementations such as `SongRec`. Please be mindful of rate limits and fair-use expectations when querying external services.
