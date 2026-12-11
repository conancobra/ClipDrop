# AGENTS.md – Projektregeln für ClipDrop

Dieses Dokument legt verbindliche Arbeits- und Sicherheitsregeln für KI-Agenten fest, die an diesem Android-Projekt (`ClipDrop`) arbeiten.

---

## 1. Wiederherstellungspunkte (Restore Points)

- **Nur auf ausdrückliche Anweisung:** Wiederherstellungspunkte (Restore Points) werden **NUR** dann erstellt, wenn der Benutzer dies ausdrücklich und explizit anweist! **Niemals** eigenmächtig oder ungefragt Sicherungspunkte anlegen.

---

## 2. Backup-Befehl (`Backup` / `backup`)

Schreibt der Benutzer als Prompt **`Backup`** (oder **`backup`**), ist exakt folgender Ablauf auszuführen:

1. **Alte Stände löschen:**
   - Alle vorherigen Versionen/Stände in `restore_points/` und `.restore_points/` vollständig löschen (einschließlich alter Unterverzeichnisse und veralteter Index-Einträge).
2. **Versionsnummer erhöhen (`+ 0.01`):**
   - In `app/build.gradle.kts` wird die Versionsnummer um `0.01` erhöht:
     - `versionName` um `0.01` erhöhen (Format `"X.YY"`, z. B. von `"1.21"` auf `"1.22"`).
     - `versionCode` passend als Ganzzahl erhöhen (z. B. von `121` auf `122`).
3. **Neuen Wiederherstellungspunkt anlegen & spiegeln:**
   - Für die neue Versionsnummer `<version>` (z. B. `1.22`) wird ein neuer Wiederherstellungspunkt im Verzeichnis
     `restore_points/v<version>/`
     erstellt **sowie identisch gespiegelt** in
     `.restore_points/v<version>/`
     (z. B. `restore_points/v1.22/` und `.restore_points/v1.22/`).
   - Gesichert werden alle relevanten Projekt- und Quelldateien (App-Code in `app/src/`, `app/build.gradle.kts`, `app/proguard-rules.pro`, Gradle-Konfiguration, `metadata.json`, `AGENTS.md`, `README.md`, `.env.example`, `.gitignore`) zusammen mit einer `MANIFEST.json`.
   - Build-/Cache-Verzeichnisse (`build/`, `.gradle/`, `.build-outputs/`, `.aistudio/`, `restore_points/`, `.restore_points/`) sowie lokale Geheimnisse/Keystores (`.env`, `debug.keystore`, `debug.keystore.base64`, `*.jks`) werden **nicht** in den Wiederherstellungspunkt kopiert.
4. **Build prüfen & in `AGENTS.md` dokumentieren:**
   - Nach der Versionserhöhung den Build (und relevante Unit-Tests) überprüfen.
   - Den neuen Wiederherstellungspunkt unten im Abschnitt **„Dokumentierte Wiederherstellungspunkte“** dieser Datei `AGENTS.md` eintragen (Version, `versionCode`, Zeitstempel, beide Pfade und Kurzbeschreibung).

---

## 3. Wichtige Projekt-Invarianten

- **App-Identität:** `applicationId = "com.mrtkrtl.clipdrop"`, `namespace = "com.example"` sowie `app_name = "ClipDrop"` (synchron zwischen `app/src/main/res/values/strings.xml` und `metadata.json`) beibehalten.
- **Signing & Keystores:** `signingConfigs`, `signingConfig`-Zuweisungen in `app/build.gradle.kts`, `debug.keystore` und `debug.keystore.base64` niemals verändern oder entfernen.
- **Download- & Extraktions-Pipelines:**
  - YouTube über `YouTubeExtractorEngine` (`NewPipeExtractor` + InnerTube-Fallback + Cobalt-Fallback) und nativen `VideoAudioMuxer` (`MediaExtractor` / `MediaMuxer`) laden; nur verifizierte Mediendateien speichern.
  - Social-Media-Plattformen (TikTok, Instagram, Facebook, X, Reddit, Pinterest) über `CobaltDownloaderEngine` bzw. direkte Medien-URLs auflösen.
  - Suno AI (`suno.com` / `suno.ai`, `PlatformType.SUNO`) über `SunoExtractorService` + `WebViewSunoBridge` (`SunoWebViewHost`) inkl. Cloudflare-/MSE-Fallback laden und stets als echte MP3-Datei über `AudioMp3Converter` (`jump3r`) sichern.
- **Mediathek & Speicherorte:**
  - Videos in `Movies/ClipDrop` (`MediaStore.Video`), Audio/MP3-Dateien in `Music/ClipDrop` (`MediaStore.Audio`) speichern; doppelte Galerie-Einträge beim App-Start über `publicMediaUri` verhindern und beim Löschen in der App die verknüpfte öffentliche Mediendatei mit entfernen.
  - Fehlerhafte oder unvollständige Downloads werden automatisch bereinigt und erscheinen nicht in der Mediathek.
  - In der Mediathek stehen die Schnellzugriff-Buttons **Audio Ordner** und **Video Ordner** sowie die MP3-Konvertierung oberhalb des Teilen-Icons zur Verfügung.
- **UI-Design:** Minimalistische Startseite mit zentrierter 3D-Download-Kugel (inkl. automatischem Reset nach Abschluss) und horizontaler Plattform-Chip-Leiste (inkl. `Suno AI`) beibehalten.

---

## 4. Dokumentierte Wiederherstellungspunkte

- Aktuelle App-Version in `app/build.gradle.kts`: `versionName = "1.21"`, `versionCode = 121`.

| Version | `versionCode` | Zeitstempel | Verzeichnisse | Beschreibung |
| --- | --- | --- | --- | --- |
| `v1.21` | `121` | `2026-12-10T21:16:00-08:00` | `restore_points/v1.21/` & `.restore_points/v1.21/` | Umstellung des Package-Namens (`applicationId`) auf `com.mrtkrtl.clipdrop`, Einführung von `AGENTS.md` sowie vollständiger Stand mit minimalistischer 3D-Startseite, YouTube-Extraktion inkl. nativem Muxer, On-Device-MP3-Konvertierung (`jump3r`), Audio-/Video-Ordner-Buttons, Galerie-Deduplizierung und integriertem Suno-AI-Downloader mit WebView-Fallback und MP3-Export. |
