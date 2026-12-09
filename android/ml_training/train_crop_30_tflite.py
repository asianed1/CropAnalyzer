"""
Train and export an on-device TensorFlow Lite classifier for CropAnalyzer's
Top 30 Southeast Asian crops (120 disease/pest/healthy classes).

Class indices are read directly from:
  ../app/src/main/assets/tflite_labels.json

Expected dataset directory layout (one folder per crop/condition or folderKey):
  dataset_root/
    rice/
      rice_blast/
        img_001.jpg ...
      rice_brown_planthopper/
      rice_tungro/
      rice_healthy/
    maize/
      maize_fall_armyworm/
      ...
    taro/
      taro_healthy/
"""

import argparse
import json
from pathlib import Path

import numpy as np
import tensorflow as tf


ASSETS_DIR = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets"
LABELS_PATH = ASSETS_DIR / "tflite_labels.json"
CONFIG_PATH = ASSETS_DIR / "tflite_model_config.json"
OUTPUT_MODEL_PATH = ASSETS_DIR / "crop_30_asia_v1.tflite"


def load_label_spec():
    with open(LABELS_PATH, "r", encoding="utf-8") as f:
        entries = json.load(f)
    entries.sort(key=lambda x: x["index"])
    return entries


def collect_samples(dataset_dir: Path, label_entries):
    exts = {".jpg", ".jpeg", ".png", ".webp"}
    paths = []
    targets = []

    for entry in label_entries:
        idx = entry["index"]
        # Support either dataset_dir/cropId/conditionId OR dataset_dir/conditionId
        candidates = [
            dataset_dir / entry["cropId"] / entry["conditionId"],
            dataset_dir / entry["conditionId"],
        ]
        class_dir = next((c for c in candidates if c.is_dir()), None)
        if class_dir is None:
            continue
        for p in sorted(class_dir.rglob("*")):
            if p.suffix.lower() in exts:
                paths.append(str(p))
                targets.append(idx)

    if not paths:
        raise RuntimeError(
            f"No labeled images found under {dataset_dir}. "
            "Organize folders by <cropId>/<conditionId> matching tflite_labels.json."
        )
    return paths, targets


def make_dataset(paths, targets, img_size, batch_size, training=False):
    ds = tf.data.Dataset.from_tensor_slices((paths, targets))
    if training:
        ds = ds.shuffle(buffer_size=min(len(paths), 4096), reshuffle_each_iteration=True)

    def _load(path, label):
        raw = tf.io.read_file(path)
        img = tf.io.decode_image(raw, channels=3, expand_animations=False)
        img = tf.image.resize(img, [img_size, img_size])
        img = tf.cast(img, tf.float32)  # MobileNetV3Small includes [0..255] preprocessing
        return img, label

    ds = ds.map(_load, num_parallel_calls=tf.data.AUTOTUNE)
    return ds.batch(batch_size).prefetch(tf.data.AUTOTUNE)


def build_model(num_classes: int, img_size: int):
    augment = tf.keras.Sequential(
        [
            tf.keras.layers.RandomFlip("horizontal_and_vertical"),
            tf.keras.layers.RandomRotation(0.15),
            tf.keras.layers.RandomZoom(0.12),
            tf.keras.layers.RandomContrast(0.15),
            tf.keras.layers.RandomBrightness(0.15),
        ],
        name="field_augmentation",
    )

    backbone = tf.keras.applications.MobileNetV3Small(
        input_shape=(img_size, img_size, 3),
        include_top=False,
        weights="imagenet",
        include_preprocessing=True,
    )
    backbone.trainable = False

    inputs = tf.keras.Input(shape=(img_size, img_size, 3), dtype=tf.float32)
    x = augment(inputs)
    x = backbone(x, training=False)
    x = tf.keras.layers.GlobalAveragePooling2D()(x)
    x = tf.keras.layers.Dropout(0.25)(x)
    outputs = tf.keras.layers.Dense(num_classes, activation="softmax")(x)
    return tf.keras.Model(inputs, outputs), backbone


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dataset", required=True, help="Root folder containing labeled 30-crop farm images")
    parser.add_argument("--epochs-head", type=int, default=8)
    parser.add_argument("--epochs-finetune", type=int, default=12)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--img-size", type=int, default=224)
    parser.add_argument("--quantize", choices=["float16", "dynamic", "int8"], default="float16")
    args = parser.parse_args()

    label_entries = load_label_spec()
    num_classes = len(label_entries)
    paths, targets = collect_samples(Path(args.dataset), label_entries)

    rng = np.random.default_rng(42)
    indices = np.arange(len(paths))
    rng.shuffle(indices)
    split = max(1, int(0.85 * len(indices)))
    train_idx, val_idx = indices[:split], indices[split:]

    train_ds = make_dataset([paths[i] for i in train_idx], [targets[i] for i in train_idx], args.img_size, args.batch_size, training=True)
    val_ds = make_dataset([paths[i] for i in val_idx], [targets[i] for i in val_idx], args.img_size, args.batch_size, training=False)

    model, backbone = build_model(num_classes, args.img_size)
    model.compile(
        optimizer=tf.keras.optimizers.Adam(1e-3),
        loss="sparse_categorical_crossentropy",
        metrics=["accuracy"],
    )
    model.fit(train_ds, validation_data=val_ds, epochs=args.epochs_head)

    # Fine-tune upper backbone layers for real farm spot/pest texture adaptation
    backbone.trainable = True
    for layer in backbone.layers[:-35]:
        layer.trainable = False
    model.compile(
        optimizer=tf.keras.optimizers.Adam(1e-4),
        loss="sparse_categorical_crossentropy",
        metrics=["accuracy"],
    )
    model.fit(train_ds, validation_data=val_ds, epochs=args.epochs_finetune)

    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    if args.quantize == "float16":
        converter.target_spec.supported_types = [tf.float16]
    elif args.quantize == "int8":
        def rep_data():
            for imgs, _ in train_ds.take(25):
                yield [imgs]
        converter.representative_dataset = rep_data
        converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
        converter.inference_input_type = tf.uint8
        converter.inference_output_type = tf.uint8

    tflite_bytes = converter.convert()
    OUTPUT_MODEL_PATH.write_bytes(tflite_bytes)

    # Keep Android runtime preprocessing config synchronized with the exported model
    config = {
        "modelFileName": OUTPUT_MODEL_PATH.name,
        "numCrops": 30,
        "numClasses": num_classes,
        "inputWidth": args.img_size,
        "inputHeight": args.img_size,
        "normalization": "raw_255",
        "confidentPixelOnlyThreshold": 0.52,
        "minAcceptableThreshold": 0.40,
    }
    CONFIG_PATH.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
    print(f"Exported {OUTPUT_MODEL_PATH} ({len(tflite_bytes) / 1024 / 1024:.2f} MB) for {num_classes} classes.")


if __name__ == "__main__":
    main()
