# Contributing to Rhythm

Thank you for your interest in contributing to Rhythm! We welcome contributions from the community. For the full contributing guide, please see the [Wiki Contributing Guide](https://github.com/cromaguy/Rhythm/wiki/Contributing).

## Quick Start

1. **Fork the repository** on GitHub
2. **Clone your fork** locally
3. **Create a feature branch** from `main`
4. **Make your changes** following the coding standards
5. **Test your changes** thoroughly
6. **Commit your changes** with clear, descriptive messages using [Conventional Commits](https://www.conventionalcommits.org/)
7. **Push to your fork**
8. **Create a Pull Request** with a clear description

## Verify this fork

Use Bash, Python 3, Android Studio's JBR 25, SDK 37.2, Build Tools 36.0.0,
NDK 28.2.13676358 and CMake 3.22.1. Set `JAVA_HOME` and `ANDROID_HOME`
and put `adb` on `PATH`. Run `scripts/verify-rhythm.sh --host-only` once
online to cache the wrapper, dependencies and lint tools. This is also the
read-only PR and main check. It runs lint and JVM tests, builds both debug
apps and test APKs, and compiles both benchmark variants.

For a clean offline run from the repository root with those caches populated,
use a disposable ARM64 API 35 AVD named `Rhythm_API_35` with synthetic data.
The script starts it with `~/.android/bin/android-cli` if stopped. Both
flavors share the debug package, so each replaces the previous APK on that
AVD and runs its entire instrumentation suite in turn.

```sh
./gradlew --offline --max-workers=4 :app:clean :native-audio:clean :macrobenchmark:clean
scripts/verify-rhythm.sh --offline
```

Run the second command alone for incremental checks. Gradle can restore
matching test results from cache. Counts are per variant and overlap.
Keep reports local under each module's `build/reports` and `build/test-results`
and runner logs under `build/verification`. Missing evidence, skips and failures
make verification fail. Inspect workflow changes during upstream merges to
keep publishing, uploads, notifications and translation sync disabled.

## 🌍 Translations

Rhythm uses **[Weblate](https://hosted.weblate.org/engage/rhythm/)** for crowd-sourced translations. This is the **only** supported way to contribute translations.

**How to translate:**
1. Visit [hosted.weblate.org/engage/rhythm/](https://hosted.weblate.org/engage/rhythm/)
2. Create a free Weblate account
3. Select your language and start translating the **Strings** component

> ⚠️ **Do not** open pull requests that modify `app/src/main/res/values-*/strings.xml` files directly. Weblate manages these files and syncs them back to the repository automatically via its own PRs. Manual edits will conflict with and be overwritten by Weblate.

[![Translation status](https://hosted.weblate.org/widget/rhythm/strings/svg-badge.svg)](https://hosted.weblate.org/engage/rhythm/)

## Code of Conduct

This project follows a code of conduct to ensure a welcoming environment for all contributors. See [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) for details.

## License

By contributing to this project, you agree that your contributions will be licensed under the same license as the project (GNU General Public License v3.0).

## Questions?

- Open a [discussion](https://github.com/cromaguy/Rhythm/discussions)
- Join our [Telegram group](https://t.me/RhythmSupport)
- Read the full [Contributing Guide](https://github.com/cromaguy/Rhythm/wiki/Contributing)

