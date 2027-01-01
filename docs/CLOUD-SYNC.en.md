# Cloud Book Sync Setup Guide for InkHome

**[Русский](CLOUD-SYNC.md)** · **[English](CLOUD-SYNC.en.md)**

InkHome downloads books (`.epub`, `.fb2`, `.fb2.zip`, `.pdf`, `.djvu`, `.mobi`, `.txt`, etc.) from your cloud into a chosen local folder in one tap — strictly one-way (never deletes cloud or local files) and with zero background services.

You can configure and sync up to three providers simultaneously: **Yandex Disk**, **Google Drive**, and **WebDAV**.

---

## 1. Yandex Disk — Easiest Setup

### Option A: 1-Tap Personal Account (Built-in PKCE, no secret)
1. On the Home screen, tap **`⋮`** next to **Book sync with cloud** → **Configure Yandex Disk**.
2. Tap **Sign in via browser (Yandex Disk)** → **Open Yandex**.
3. Sign in with your phone or email, copy the verification code shown on screen, return to InkHome, and tap **Paste code from clipboard** → **Confirm code**.
4. Pick your cloud folder (**Browse cloud folder**) and local device folder → **Save**.

### Option B: Public Folder Link (No sign-in required)
1. Share a book folder on Yandex Disk and copy its public link (`https://disk.yandex.ru/d/...`).
2. In InkHome, open **Configure Yandex Disk**, paste the link into **2. Cloud folder**, choose your local folder → **Save**.

---

## 2. WebDAV — Zero Developer Consoles, Zero User Limits

**WebDAV** is the open e-reader sync standard (also used by KOReader and others). It works out of the box with **Yandex Disk**, **Mail.ru Cloud**, **Nextcloud / OwnCloud**, **pCloud**, and home **NAS** servers over HTTPS.

1. Open **`⋮`** → **Configure WebDAV**.
2. Pick a preset:
   - **Yandex** → `https://webdav.yandex.ru`
   - **Mail.ru** → `https://webdav.cloud.mail.ru`
   - **Custom** → enter your Nextcloud / NAS HTTPS URL
3. Enter your **username/email** and an **App Password**:
   - **Yandex ID:** [id.yandex.ru/security/app-passwords](https://id.yandex.ru/security/app-passwords) → *Files (WebDAV)*.
   - **Mail.ru:** Account Settings → *Security → Passwords for external apps*.
   - **Nextcloud:** Settings → *Security → App passwords*.
4. Tap **Browse cloud folder**, pick your local folder → **Save**.

---

## 3. Google Drive

### Option A: Public Folder Link — No Sign-In & No 100-User Limit!
1. Share your book folder in Google Drive as **Anyone with the link → Viewer** and copy the folder URL (`https://drive.google.com/drive/folders/...`).
2. In InkHome, open **`⋮`** → **Configure Google Drive**, paste the link into **2. Cloud folder** (skip signing in!), pick your local folder → **Save**.
3. Works with zero OAuth sign-in, zero Google warning screen, and zero 100-user limit.

### Option B: Private Folder — 1-Tap Sign-In (Built-in Android Client ID)
1. Open **`⋮`** → **Configure Google Drive** → **Sign in via browser (Google Drive)**.
2. Sign in to your Google account. Because InkHome is a free open-source app without Google's paid commercial CASA audit, Google displays a one-time warning screen: tap **Advanced → Go to InkHome** and grant read-only Drive access (`drive.readonly`).
3. Return to InkHome, choose your cloud folder and local folder → **Save**.

### Google's ~100-User Limit & Using Your Own Client ID
Google restricts unverified OAuth apps requesting `drive.readonly` to roughly **100 users**.

If Google reports that the app limit has been reached (or if you prefer your own credentials), you can create a free personal **OAuth Client ID** in ~3 minutes:
1. Open [Google Cloud Console](https://console.cloud.google.com/) and create a project (e.g., `MyInkHome`).
2. Under **APIs & Services → Library**, enable **Google Drive API**.
3. Under **Google Auth Platform → Audience**, choose *External*, fill in your contact email under **Branding**, and click **Publish App** (*In production* — important so refresh tokens don't expire every 7 days).
4. Under **Google Auth Platform → Clients**, click **Create client**:
   - **Application type:** `Desktop app`
   - **Name:** `InkHome`
   - Copy the generated **Client ID** and **Client Secret**.
5. In InkHome, open **Configure Google Drive** → tap **Custom Client ID (if Google limit reached)** and enter your `Client ID` and `Client Secret` once — they are stored locally and preserved across all future InkHome updates.
