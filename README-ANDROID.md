# Depusic — Native Android

This is the independent Android application project. The existing website/PWA remains in the repository root and is not modified by this module.

## Stack
- Kotlin
- Jetpack Compose
- AndroidX Media3 (ExoPlayer + MediaSession)
- Room for the local music catalogue
- DataStore for app preferences

## Build
The project is built in CI with JDK 17, Android SDK 36 and Gradle 8.13.

The first milestone is the native application shell. Playback service, local media indexing, persistence, lyrics, artwork and the remaining approved features will be added in separate, testable steps.

## Brand
Depusic is an independent product. The app must not contain third-party assistant branding or identity.
