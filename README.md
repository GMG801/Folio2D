# Folio 2D for BOOX
Infinite sketchbook with the Folio native ink adapter, Onyx raw ink, front buffer preview and Android pen fallback.

Download the artifact from Actions, extract the ZIP and install the debug APK. Open a drawing and check Ink > BOOX instant ink. Use solid Pen with E-ink mode on. Try Onyx raw ink and Front buffer separately. Check short taps, continuous strokes, palm rejection, undo and alignment after pinch zoom. The included BOOX optimization profile targets app.folio.flat.debug and is optional. It is not a drawing.

This debug app has separate storage. Back up drawings with File > Save project before replacing a debug build. Hosted runners can sign new builds with different debug keys.

## Build
Run the manual workflow or use bash assemble.sh on Linux with Gradle 8.9, JDK 17 and Android SDK 35. The script stages the root sources into the Android app module before compilation. Edit the root copies.
