// Synapse 1st MVP: Kotlin/Compose app + C++17 NDK core. Debug builds only —
// a release needs the owner's signing key, which is not in this repository.
plugins {
    id("com.android.application") version "8.11.1" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}
