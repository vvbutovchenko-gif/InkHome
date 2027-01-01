# Dynamic Sleep & Power-Off Wallpapers Guide

**[Русский](WALLPAPER-SETUP.md)** · **[English](WALLPAPER-SETUP.en.md)**

Starting with **InkHome 1.2.1**, you can independently configure Sleep and Power-Off wallpaper behavior:

- **Sleep:**
  - **Image** — manually prepared monochrome image.
  - **Cover** — automatically updates to the cover of the book you open (`Moon+ Reader`, `AlReaderX`, `KOReader`, etc.).
  - **Page** — transparent sleep on Meebook (MEE OS): keeps the currently open book page on screen during sleep with zero extra setup.
- **Power-Off:**
  - **Image** — manually prepared monochrome image.
  - **Book cover** — automatically updates to the cover of the book you open.

> **Why is a one-time selection in MEE OS system Wallpapers needed for "Book cover" mode?**
> Without root access, third-party launchers cannot edit private settings of the system `com.haoqing.wallpaper` app. Instead, InkHome updates stable monochrome cover PNGs in-place inside **`/sdcard/Wallpaper/`**, and you point system Wallpapers to them **once**. Every subsequent book you open automatically updates the cover.

---

## Step 1. Configure InkHome (One-Time)

1. Open **InkHome Settings** (top-right icon on the Home screen) → **Wallpapers**.
2. In the **Sleep** card, pick your mode:
   - **Page** — activates MEE OS transparent sleep immediately; skip Step 2.
   - **Cover** — shows the opened book's cover during sleep.
3. In the **Power-Off** card, pick **Book cover**.
4. Choose **Fit** or **Crop** and tap **Connect Wallpaper folder**.
5. The system folder picker opens directly inside **`Wallpaper`** — tap **Use this folder → Allow**.

| InkHome Wallpapers Screen |
| :---: |
| ![InkHome Wallpapers](screenshots/wallpaper-inkhome.png) |

InkHome immediately exports two stable files inside `/sdcard/Wallpaper/` (or one if only one slot uses Book cover):
- `inkhome-current-poweroff.png` — Power-Off auto cover (appears **first / left** on page `2/2`).
- `inkhome-current-sleep.png` — Sleep auto cover (appears **second / right** on page `2/2`).

---

## Step 2. Bind the Sleep Auto Cover in System Wallpapers (One-Time)

*(Skip if Sleep is set to **Page**.)*

1. Scroll down in InkHome **Wallpapers** and tap **Open Wallpapers** (or *Settings → Wallpaper*).
2. Tap the left card (**Standby / Sleep**).
3. Tap the **Image** card (top-left airplane preview).
4. Tap the first row (**Select image**).

| 1. System Wallpapers | 2. Standby Modes | 3. Image Settings |
| :---: | :---: | :---: |
| ![System Wallpapers](screenshots/wallpaper-meeos-main.png) | ![Standby Modes](screenshots/wallpaper-meeos-standby.png) | ![Image Settings](screenshots/wallpaper-meeos-image.png) |

5. On **page `1/2`**, **uncheck** the default stock picture (otherwise MEE OS will rotate between the stock picture and your book cover).
6. Swipe right-to-left to **page `2/2`** and check the **right (second) cover** (`inkhome-current-sleep.png`).
7. Tap **←** (back) and tap **Apply / Select** at the bottom.

| 4. Page 1/2 — Uncheck default image | 5. Page 2/2 — Select the matching slot |
| :---: | :---: |
| ![Page 1/2](screenshots/wallpaper-meeos-picker-p1.png) | ![Page 2/2](screenshots/wallpaper-meeos-picker-p2.png) |

---

## Step 3. Bind the Power-Off Auto Cover in System Wallpapers (One-Time)

1. From the main system **Wallpapers** screen, tap the right card (**Power-Off**).
2. Tap **Select image**.
3. On **page `1/2`**, **uncheck** the default stock power-off picture.
4. Swipe to **page `2/2`** and check the **left (first) cover** (`inkhome-current-poweroff.png`).
5. Tap **←** (back) and tap **Apply / Select** at the bottom.

---

## Done!

- Whenever you open any book from InkHome's shelf or Library (in **Moon+ Reader**, **AlReaderX**, **KOReader**, etc.), InkHome overwrites `inkhome-current-sleep.png` and `inkhome-current-poweroff.png` in-place with zero duplicate files.
- Seeing two identical book covers on page `2/2` is expected when both slots use **Book cover**: the **left** file belongs to *Power-Off* (`inkhome-current-poweroff.png`) and the **right** file belongs to *Sleep* (`inkhome-current-sleep.png`), allowing independent *Fit* / *Crop* settings.
