# Depusic

**Depusic** is a classic dark-and-gold personal music player PWA.

## Current starter features
- Responsive mobile-first interface
- Local audio file selection and playback (browser session)
- Direct audio URL playback
- Basic queue navigation, seeking, volume and favorites
- Lyrics lookup through LRCLIB, including synchronized LRC lyrics when available
- PWA manifest and service worker for app installation and shell caching

## Publish with GitHub Pages
1. Create a new public repository named `Depusic`.
2. Upload all files and folders from this project ZIP to the repository root.
3. Open **Settings → Pages**.
4. Under **Build and deployment**, choose **Deploy from a branch**.
5. Select branch `main`, folder `/ (root)`, then Save.
6. Wait for deployment and open the Pages URL. On Android Chrome, use the browser menu → **Install app** or **Add to Home screen**.

## Important limitations in this first version
- Local file playback uses browser object URLs. Selected files are not permanently imported into a durable music library yet; reselect them after a full app restart.
- Online playback requires a direct audio file/stream URL. A normal webpage, YouTube page, Spotify page, or protected stream URL will not work as an HTML audio source.
- Lyrics are looked up using track title and artist via LRCLIB. Results and synchronized lyrics depend on availability and network access.
- Automatic audio fingerprint recognition is not active yet. It requires a recognition provider/service and a protected backend for API credentials. Do not put private API keys in client-side JavaScript.
- A web PWA cannot provide every native Android audio feature. System-wide equalizer access, robust background playback, media-session integration and advanced audio effects may require a native Android wrapper or a dedicated backend/native layer.

## Development
Edit `index.html`, `style.css`, and `app.js`. Increment the cache name in `service-worker.js` after significant changes so installed clients receive the update.
