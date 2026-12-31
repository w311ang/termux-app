# Package variants

Use the POSIX wrapper from a Git checkout with Python 3 and JDK 11:

    ./gradlew assembleDebug -PpackageSuffix=a

This builds Termua (com.termua). Use one lowercase ASCII letter except x
(reserved for Termux). Omitting the option or choosing j builds Termuj in place.
Other letters create a fresh ignored build/termuLETTER-*/ tree each time.
Find app/build/outputs/apk/debug under the printed directory. Remove old
variant directories after collecting artifacts. Only Git-tracked build inputs
(including working edits) and local.properties are copied. Use an absolute SDK path.
The wrapper option is not supported by direct Gradle, gradlew.bat or Android Studio.

For GitHub Actions, run Build and Build plugins with the same package_suffix.
Push and release builds keep j. Use the matching bootstrap, plugins and .deb
files for each installation. The signing key stays the same, but Android treats
different package names as separate apps with independent data and settings.

The main launcher displays the uppercase suffix above the cursor. Both adaptive
and Android 7 icons share the same path. The default J is checked in for builds
that skip variant.py. The outlines in launcher-letters.json are from
[IBM Plex Mono Bold](https://github.com/google/fonts/tree/main/ofl/ibmplexmono)
(SIL OFL 1.1), centered at (65, 54) and fitted to 15 × 16 viewport units.
No font files or font tools are required to build the app.
The Build plugins workflow applies that same letter to all eight plugin launchers via plugin-icons.py.
