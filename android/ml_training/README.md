# CropAnalyzer On-Device TFLite Model Setup (Top 30 Southeast Asian Crops)

CropAnalyzer's Android engine (`TfliteCropClassifier.kt` + `LocalDiagnosticEngine.kt`) is wired to run **TensorFlow Lite (`org.tensorflow:tensorflow-lite:2.16.1`)** completely offline across all **30 Southeast Asian crops (120 classes)** defined in `app/src/main/assets/tflite_labels.json`.

## Adding Your Trained `.tflite` Model
1. Collect outdoor field photos organized into `<cropId>/<conditionId>/` folders matching `app/src/main/assets/tflite_labels.json` (for example: `rice/rice_blast/`, `maize/maize_fall_armyworm/`, `durian/durian_phytophthora/`, ..., `taro/taro_healthy/`).
2. Install Python 3.10+ and TensorFlow (`pip install tensorflow numpy`), then train and export:
   ```bash
   python3 train_crop_30_tflite.py --dataset /path/to/sea_30_crops_dataset --quantize float16
   ```
3. The script writes:
   - `app/src/main/assets/crop_30_asia_v1.tflite`
   - `app/src/main/assets/tflite_model_config.json` (matching the exported input tensor dimensions and normalization)
4. Push to GitHub (`main` branch) to trigger `.github/workflows/android-build.yml` and download the `.apk` with the bundled `.tflite` model.

## Graceful Fallback Behavior
If `crop_30_asia_v1.tflite` is not placed in `app/src/main/assets/` yet, the APK still compiles cleanly and automatically uses the offline color + 2-question diagnostic rules + Wi-Fi-first online second opinion until the trained `.tflite` weights are added.
