# Build Variants Documentation

## Overview

Rhythm uses Android build variants (product flavors) to create different builds for different distribution channels while maintaining a single codebase. There are two flavors on the `distribution` dimension: `fdroid` and `github`.

## Rhythm Personal

Both flavors use `app.nima.rhythm` for release, `app.nima.rhythm.debug` for development and `app.nima.rhythm.benchmark` for profiling. The code namespace remains `chromahub.rhythm.app`. Only manual upgrades are supported. Both flavors share data within the same build type when signed by the same key.

For a local release, set `RHYTHM_SIGNING_PROPERTIES` for that invocation to the absolute path of a private Java properties file outside the checkout. Keep the keystore outside the checkout too. Supply `store_file` (absolute path), `store_password`, `key_alias`, `key_password` and `certificate_sha256` (the expected certificate fingerprint in hex, with optional colons). Verify this fingerprint against the independently retained signing certificate. Keep credentials out of command arguments and disable configuration caching for signing. Back up the key and recovery information separately before use.

Debug, IDE sync and checks require no owner credentials. The verification runner generates a disposable certificate for signing validation. Never distribute test-signed builds or configure the owner key in CI.

Automatic copies live in private app storage and are lost on uninstall. Export manually before removing the app. Playlist sync uses a package-named child of the selected folder. Select the folder again after restoring settings or library data.

## Quick Reference

```bash
# Build commands
./gradlew --no-configuration-cache assembleFdroidRelease      # For F-Droid
./gradlew --no-configuration-cache assembleGithubRelease      # For GitHub Releases

# List all build variants
./gradlew tasks --all | grep assemble
```

## Build Configuration

### Flavor Dimension: `distribution`

All flavors belong to the `distribution` dimension, ensuring they're mutually exclusive.

### Product Flavors

#### 1. `fdroid`
**Purpose:** F-Droid repository distribution  
**Package:** `app.nima.rhythm`
**Version Suffix:** `-fdroid`

**BuildConfig Flags:**
```kotlin
ENABLE_YOUTUBE_MUSIC = true
ENABLE_SPOTIFY_SEARCH = true
ENABLE_LYRICALLY_API = true
ENABLE_DEEZER = true
ENABLE_LRCLIB = true
ENABLE_BETTERLYRICS = true
ENABLE_WIKIPEDIA = true
FLAVOR = "fdroid"
```

**Default Settings:** All features enabled. APIs disabled by default. Upstream updates disabled.

**Philosophy:** FOSS users expect maximum functionality. F-Droid isn't bound by corporate app store policies, and opt-in defaults ensure compliance.

---

#### 2. `github`
**Purpose:** Direct GitHub releases  
**Package:** `app.nima.rhythm`
**Version Suffix:** `-gh`

**BuildConfig Flags:**
```kotlin
ENABLE_YOUTUBE_MUSIC = true
ENABLE_SPOTIFY_SEARCH = true
ENABLE_LYRICALLY_API = true
ENABLE_DEEZER = true
ENABLE_LRCLIB = true
ENABLE_BETTERLYRICS = true
ENABLE_WIKIPEDIA = true
FLAVOR = "github"
```

**Default Settings:** All features enabled. APIs enabled by default. Upstream updates disabled.

**Use Case:** Users who download directly from GitHub releases get the full-featured experience.

---

## How BuildConfig Flags Work

### 1. Compile-Time Conditional Compilation

Flags are defined in `app/build.gradle.kts`:

```kotlin
buildConfigField("boolean", "ENABLE_YOUTUBE_MUSIC", "true")
```

### 2. Runtime API Initialization

APIs are initialized conditionally in `NetworkClient.kt`:

```kotlin
val ytmusicApiService: YTMusicApiService? = if (BuildConfig.ENABLE_YOUTUBE_MUSIC) {
    ytmusicRetrofit.create(YTMusicApiService::class.java)
} else null
```

### 3. Settings UI Adaptation

UI components check BuildConfig before rendering:

```kotlin
if (BuildConfig.ENABLE_YOUTUBE_MUSIC) {
    ApiServiceRow(title = "YouTube Music", ...)
}
```

### 4. Runtime Feature Checks

Code checks both BuildConfig AND user settings:

```kotlin
fun isYTMusicApiEnabled(): Boolean =
    BuildConfig.ENABLE_YOUTUBE_MUSIC && (appSettings?.ytMusicApiEnabled?.value ?: false)
```

**Flag Meanings:**
- `ENABLE_SPOTIFY_SEARCH` controls metadata/artwork search only. Rhythm does not stream from Spotify.
- `ENABLE_YOUTUBE_MUSIC` controls YouTube Music artwork/metadata lookup only.
- `ENABLE_LYRICALLY_API`, `ENABLE_LRCLIB` and `ENABLE_BETTERLYRICS` enable their respective lyric providers.
- `ENABLE_DEEZER` enables Deezer artwork lookup.
- `ENABLE_WIKIPEDIA` enables Wikipedia artist bios.

**Default Settings by Variant:**
- **F-Droid:** APIs disabled by default (opt-in for compliance)
- **GitHub:** APIs enabled by default (opt-out available)

**This ensures:**
- Build variants properly control feature availability
- Users can toggle features on/off within allowed limits
- F-Droid compliance through opt-in defaults
- Single codebase maintains all variants

---

## Variant-Specific Sources

### Directory Structure

```
app/src/
├── main/                      # Shared code and resources
├── fdroid/
│   ├── java/.../infrastructure/network/presence/DiscordPresencePlatform.kt
│   └── res/values/config.xml
└── github/
    ├── AndroidManifest.xml    # Adds Discord <queries>
    ├── java/.../infrastructure/network/presence/DiscordPresencePlatform.kt
    ├── java/com/discord/socialsdk/rpc/  # AIDL bridge interfaces
    └── res/values/config.xml
```

### Resource Flags

Each variant has a `res/values/config.xml` that currently holds only comments documenting that all feature flags are enabled for that distribution channel. Feature differences are implemented through the flavor source sets (Discord presence) and `BuildConfig.FLAVOR` checks (update defaults and onboarding update options).

---

## Build Output

### APK Naming Convention

```
Rhythm-{versionName}-{flavorVariant}{-abi}.apk
```

ABI splits produce `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86` APKs plus a universal APK.

**Examples (current release):**
```
Rhythm-5.7.521.1434-fdroidRelease-arm64-v8a.apk
Rhythm-5.7.521.1434-githubRelease-armeabi-v7a.apk
```

### Output Locations

**APKs:**
```
app/build/outputs/apk/fdroid/release/
app/build/outputs/apk/github/release/
```

**App Bundles (AAB):**
```
app/build/outputs/bundle/fdroidRelease/
app/build/outputs/bundle/githubRelease/
```

---

## Testing Variants

### Build All Variants

```bash
# Release builds
./gradlew --no-configuration-cache assembleRelease

# Debug builds
./gradlew assembleDebug

# Specific variant
./gradlew assembleFdroidDebug
```

### Install Specific Variant

```bash
# Install F-Droid debug
./gradlew installFdroidDebug

# Install GitHub release
adb install app/build/outputs/apk/github/release/Rhythm-*.apk
```

### Verify BuildConfig Values

After building, check generated BuildConfig:

**F-Droid:**
```
app/build/generated/source/buildConfig/fdroid/release/chromahub/rhythm/app/BuildConfig.java
```

Should contain:
```java
public static final boolean ENABLE_YOUTUBE_MUSIC = true;
public static final boolean ENABLE_SPOTIFY_SEARCH = true;
```

**GitHub:**
```
app/build/generated/source/buildConfig/github/release/chromahub/rhythm/app/BuildConfig.java
```

Should contain:
```java
public static final boolean ENABLE_YOUTUBE_MUSIC = true;
public static final boolean ENABLE_SPOTIFY_SEARCH = true;
```

---

## CI/CD Integration

### GitHub Actions

[Android CI](../.github/workflows/android.yml) checks both flavors on main pushes and PRs targeting main. Only trusted main pushes may save Gradle caches. The workflow publishes no releases or artifacts.

### F-Droid Metadata

Add to `.fdroid.yml` or `metadata/*.yml`:

```yaml
Builds:
  - versionName: 5.7.521.1434
    versionCode: 575211434
    gradle:
      - fdroid

    # F-Droid will automatically use the fdroid flavor
```

---

## Troubleshooting

### Issue: Wrong variant built

**Symptom:** APK has unexpected features enabled/disabled  
**Solution:** Verify you ran the correct assemble task (e.g., `./gradlew --no-configuration-cache assembleFdroidRelease`)

### Issue: UI shows disabled features

**Symptom:** F-Droid build hides YouTube Music settings  
**Solution:** Check `BuildConfig.ENABLE_YOUTUBE_MUSIC` in generated files

### Issue: Null pointer when calling API

**Symptom:** Crash when accessing `ytmusicApiService`  
**Solution:** Ensure null-safe access:
```kotlin
if (ytmusicApiService != null) {
    ytmusicApiService.search(...)
}
```

### Issue: Build fails with variant not found

**Symptom:** `Task 'assembleFdroid' not found`  
**Solution:** Use full variant name: `assembleFdroidRelease` or `assembleFdroidDebug`

---

## Maintenance

### Adding a New Build Variant

1. **Add flavor in `app/build.gradle.kts`:**
```kotlin
create("newvariant") {
    dimension = "distribution"
    buildConfigField("boolean", "ENABLE_YOUTUBE_MUSIC", "true")
    versionNameSuffix = "-new"
}
```

2. **Create variant directory:**
```bash
mkdir -p app/src/newvariant/res/values
```

3. **Add config.xml:**
```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <!-- New variant configuration -->
</resources>
```

4. **Test build:**
```bash
./gradlew assembleNewvariantRelease
```

### Removing a Build Variant

1. Delete flavor block from `build.gradle.kts`
2. Remove `app/src/variantname/` directory
3. Sync Gradle: `./gradlew --refresh-dependencies`

---

## Best Practices

### 1. Version Consistency
- All variants share the same `versionCode` and `versionName`
- Only `versionNameSuffix` differs for logging and build output

### 2. Feature Parity
- F-Droid and GitHub share all BuildConfig feature flags; currently the only flavor-specific feature is Discord Rich Presence (GitHub only)

### 3. Testing
- Test each variant separately before release
- Ensure disabled features don't appear in UI
- Verify API calls are actually blocked

### 4. Documentation
- Keep this document updated when adding/removing features
- Document any variant-specific behavior

---

## FAQ

**Q: Can I install multiple variants on the same device?**  
Release, debug and benchmark builds can coexist with each other and upstream Rhythm.

**Q: Which variant should I use for local development?**  
A: Use `fdroid` or `github` debug builds for full feature access during development.

**Q: How do I know which variant is installed?**  
A: Check the version shown in Settings → Updates & Info → About or check the version suffix in logs.

**Q: Can users switch between variants?**  
For an in-place flavor change, use a compatible version code, build type and signing key.

**Q: Why not use separate apps with different package names?**  
A: A single package name simplifies distribution across different channels.

---

## Related Documentation

- [Build Instructions](../wiki/Build-Instructions.md)
- [Contributing Guide](CONTRIBUTING.md)

---

*Last Updated: December 15, 2026*
*Rhythm Music Player Build System Documentation*
