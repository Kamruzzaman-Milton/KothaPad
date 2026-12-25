KothaPad.apk (Uncompressed, 16 KB page-aligned, Sherpa-ONNX + Settings IME/Model draft fixes included)
Total size: 46,757,161 bytes (~44.6 MiB)
SHA-256: b1a72ac76cff097e48c6307e104981f31769de256f6deffad22d3eda7b96b869
Signing cert SHA-256: ab37df81a361517ec0662286717c9ea5d2c68f6cc80e9d65c6c6a0010bf5643c

Why split?
AI Studio's workspace export truncates the single root KothaPad.apk at ~22.5 MiB (23,592,960 bytes).
Each part below is <= 15 MiB so kothapad.zip preserves all bytes intact.

How to join back into KothaPad.apk:
- Termux / Linux / macOS:
  cat KothaPad.apk.00.part KothaPad.apk.01.part KothaPad.apk.02.part > KothaPad.apk

- Windows (Command Prompt):
  copy /b KothaPad.apk.00.part+KothaPad.apk.01.part+KothaPad.apk.02.part KothaPad.apk

Verify on Termux / Linux:
  sha256sum KothaPad.apk
  # Expected: b1a72ac76cff097e48c6307e104981f31769de256f6deffad22d3eda7b96b869
