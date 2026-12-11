# AGENTS.md – Projektregeln für Hochzeit Live

Dieses Dokument legt verbindliche Arbeits- und Sicherheitsregeln für KI-Agenten fest, die an diesem Android-Projekt (`Hochzeit Live`) arbeiten.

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
     - `versionName` um `0.01` erhöhen (Format `"X.YY"`, z. B. von `"2.02"` auf `"2.03"`).
     - `versionCode` passend als Ganzzahl erhöhen (z. B. von `202` auf `203`).
3. **Neuen Wiederherstellungspunkt anlegen & spiegeln:**
   - Für die neue Versionsnummer `<version>` (z. B. `2.03`) wird ein neuer Wiederherstellungspunkt im Verzeichnis
     `restore_points/v<version>/`
     erstellt **sowie identisch gespiegelt** in
     `.restore_points/v<version>/`
     (z. B. `restore_points/v2.03/` und `.restore_points/v2.03/`).
   - Gesichert werden alle relevanten Projekt- und Quelldateien (App-Code, Gradle-Konfiguration, Ressourcen, Webseiten-Assets in `app/src/main/assets/website/`, `metadata.json`, `AGENTS.md`, `ANLEITUNG.md` usw.) zusammen mit einer `MANIFEST.json`.
   - Build-/Cache-Verzeichnisse (`build/`, `.gradle/`, `.build-outputs/`) sowie lokale Geheimnisse/Keystores (`.env`, `debug.keystore`, `*.jks`) werden **nicht** in den Wiederherstellungspunkt kopiert.
4. **Build prüfen & in `AGENTS.md` dokumentieren:**
   - Nach der Versionserhöhung den Build überprüfen.
   - Den neuen Wiederherstellungspunkt unten im Abschnitt **„Dokumentierte Wiederherstellungspunkte“** dieser Datei `AGENTS.md` eintragen (Version, `versionCode`, Zeitstempel, beide Pfade und Kurzbeschreibung).

---

## 3. Wichtige Projekt-Invarianten

- **App-Identität:** `applicationId = "com.mrtkrtl.hochzeit"` und `namespace = "com.example"` beibehalten.
- **Signing & Keystores:** `signingConfigs`, `signingConfig`-Zuweisungen in `app/build.gradle.kts`, `debug.keystore` und `debug.keystore.base64` niemals verändern oder entfernen.
- **Übersetzung („Hinweis vor Beginn“):** Ausschließlich `gemini-3.5-flash-lite` mit benutzerdefiniertem Gemini-API-Key verwenden; bei fehlendem API-Key beim Sync-Klick Daten lokal speichern und Fokus zur API-Key-Eingabe in der Einrichtung wechseln.
- **Hochzeitsbilder:** Zwei Bild-Slots (`Bild 1` links, `Bild 2` rechts neben der Kopfzeile auf der Webseite), lokale Optimierung auf max. `1200 px` an der längeren Seite mit `80 %` JPEG-Qualität ohne Gemini-API, gemeinsame Synchronisation über „Hochzeitsdaten speichern und synchronisieren“.

---

## 4. Dokumentierte Wiederherstellungspunkte

- Aktuelle App-Version in `app/build.gradle.kts`: `versionName = "2.13"`, `versionCode = 213`.

| Version | `versionCode` | Zeitstempel | Verzeichnisse | Beschreibung |
| --- | --- | --- | --- | --- |
| `v2.03` | `203` | `2026-11-30T00:27:43-08:00` | `restore_points/v2.03/` & `.restore_points/v2.03/` | Stand nach Einführung von `AGENTS.md`, Zwei-Bild-Upload (links & rechts neben der Kopfzeile) inkl. lokaler Optimierung (`max. 1200 px`, `80 % JPEG`), F5-Fix für Bild & Hintergrundmusik sowie exklusiver `gemini-3.5-flash-lite`-Übersetzung (Website-Bundle `2026-11-30-wedding-photo-v16`). |
| `v2.04` | `204` | `2026-12-01T01:30:30-08:00` | `restore_points/v2.04/` & `.restore_points/v2.04/` | RTMP-Socket-Fix (`SocketType.JAVA`) inkl. detaillierter Stream-Fehleranzeige (`lastError`) und automatischer Kamera-Ausrichtung nach Stream-Ende sowie optionale Bankverbindung (Kontoinhaber, IBAN, BIC mit Kopierfunktion) im geschützten Gästebereich (Website-Bundle `2026-11-30-gift-bank-v18`). |
| `v2.05` | `205` | `2026-12-02T00:11:00-08:00` | `restore_points/v2.05/` & `.restore_points/v2.05/` | Event-Profile-Verwaltung (Erstellen, Umbenennen, Löschen inkl. FTP-Unterordner unter `livestream/`, profilbezogene Sprachen, Begrüßung, Hintergrundmusik & Design-Studio), verallgemeinerte Event-Texte/Chat/Geschenktexte und automatischer Vollbildwechsel nach Livestream-Start (Website-Bundle `2026-12-01-theme-studio-v24`). |
| `v2.06` | `206` | `2026-12-03T00:13:02-08:00` | `restore_points/v2.06/` & `.restore_points/v2.06/` | Profilabhängiger Einstellungsbereich „Feuerwerk“ („Feuerwerk aktivieren“, standardmäßig AUS) mit sofortiger Webseiten-Synchronisation ohne Neuinstallation, bildschirmfüllender bunter Hintergrund-Feuerwerksanimation nach Gäste-Login im Zustand „Vor dem Event“ sowie aktualisierter Fußzeile „Privater Events- Gästebereich, erstellt von Mur@t K@rt@l“ (Website-Bundle `2026-12-03-fireworks-v26`). |
| `v2.07` | `207` | `2026-12-03T00:51:56-08:00` | `restore_points/v2.07/` & `.restore_points/v2.07/` | Sofortige automatische Live-Synchronisation aller Funktionsänderungen unter „Webseite“ (Event-Status, Sprachen, Eventbilder, Aufzeichnungen-Schalter, Hintergrundmusik, Feuerwerk, Text-/Begrüßungs-/Geschenkfelder und Webdesign inkl. Live-Theme-Polling in `guest_api.php`) mit serieller Server-Synchronisation und Umbenennung zu „Eventbilder & Aufzeichnungen“ sowie „Hintergrundmusik & Feuerwerk“ (Website-Bundle `2026-12-03-autosync-v27`). |
| `v2.08` | `208` | `2026-12-04T00:27:00-08:00` | `restore_points/v2.08/` & `.restore_points/v2.08/` | Strikte FTP-/SFTP-Zielordnerprüfung pro Event-Profil für „Webseite installieren“ und „Webseite aktualisieren“ mit Hinweisfenstern gegen versehentliches Überschreiben/Löschen vorhandener Profildaten, plus 3-stufige Zugangskontrolle, Telefonbuch-Import, SMS-/WhatsApp-Einladungen, 5-stellige Profil-IDs und mehrsprachige automatische Chat-Moderation (Website-Bundle `2026-12-03-profile-id-replay-v32`). |
| `v2.09` | `209` | `2026-12-05T00:36:00-08:00` | `restore_points/v2.09/` & `.restore_points/v2.09/` | Profilabhängiger Bereich „Veranstaltungsort“ (Vereins-/Ortsname, Straße, Hausnummer, PLZ, Ort) mit automatischer Anzeige am Ende der Gästeseite nach Login inkl. eingebetteter Google-Maps-Karte und Button „Navigation starten“, plus Live-Vollbildbutton mit Top-Hover-Schließen, entferntem YouTube-Linkkopieren-Icon, Administrator-Zugang, minimaler Anmeldeansicht sowie zweistufiger Chat-Moderation (Website-Bundle `2026-12-05-venue-map-v38`). |
| `v2.10` | `210` | `2026-12-07T11:13:24-08:00` | `restore_points/v2.10/` & `.restore_points/v2.10/` | Bild-Lightbox-Pop-up mit Schließen-Kreuz, kompakte Chatzeilen, Live-Zähler „Online Gäste“, reiner Nachrichten-Chat ohne Online-/Offline-Statusmeldungen, Profil-Batch-Update bei „Webseite aktualisieren“, automatischer Vollbild-Exit nach Stream-Ende, Element-Schalter (PayPal, Überweisung, Ort, Bild 1/2, Musik, Chatroom) ohne Hilfetexte sowie Schnellzugriff-Pop-up neben „Zugangskontrolle“ (Website-Bundle `2026-12-07-chat-messages-only-v46`). |
| `v2.11` | `211` | `2026-12-10T00:39:32-08:00` | `restore_points/v2.11/` & `.restore_points/v2.11/` | Automatische Deaktivierung des Bildschirm-Timeouts (`FLAG_KEEP_SCREEN_ON` / `keepScreenOn`) während aktiver oder wiederverbindender Livestreams mit sauberer Wiederherstellung nach Stream-Ende (Website-Bundle `2026-12-07-chat-messages-only-v46`). |
| `v2.12` | `212` | `2026-12-10T02:59:30-08:00` | `restore_points/v2.12/` & `.restore_points/v2.12/` | Livestream-Player auf der Gästewebseite standardmäßig mit aktiviertem Ton (`mute=0`, automatisches Entstummen in `onReady`, Fallback bei Autoplay-Blockierung) und integrierter Ton-Schaltfläche oben links im Player inkl. Vollbildunterstützung (Website-Bundle `2026-12-10-live-sound-v47`). |
| `v2.13` | `213` | `2026-12-10T04:13:15-08:00` | `restore_points/v2.13/` & `.restore_points/v2.13/` | Vertikale Kamerazoom-Steuerung (`+` / `–` inkl. aktueller Zoom-Anzeige) am rechten Rand von Vollbild-Livestream und Studio-Vorschau mit direkter Anbindung an `Camera2Source` (`getZoomRange`, `setZoom`, `getZoom`) über `StreamController` (Website-Bundle `2026-12-10-live-sound-v47`). |

