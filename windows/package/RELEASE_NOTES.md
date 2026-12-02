**Win.apk 1.1.** Win.apk runs Android apps directly on your Windows 10/11 (x64) PC, as ordinary Windows programs: each app gets its own window, Start menu entry and notifications, with no emulator and no virtual machine. It is an unofficial port of [Mac.apk](https://github.com/kksimp/Mac.apk).

> Not code-signed yet: SmartScreen may warn. Click **More info**, then **Run anyway**.

## What's new in 1.1

### App fixes
Fixed problems that kept apps from starting or working, among them AliExpress, Dreamehome, soundcore, Google Chrome, WhatsApp, Clalit, Roborock, Wolt, Mi Fitness, Hebrew Calendar and Sefaria. Cheque deposit now works in Mizrahi Tefahot and Bank Hapoalim.

### New
- **Windows Hello** for apps that ask for a fingerprint, face or screen lock.
- **Links from e-mail open in the app**, through Win.apk's Chrome extension.
- **Other stores:** OgenPlay (off by default).
- **A warning** before a copy from another developer replaces an installed app.
- **A picture file** in place of the camera.
- **Printing** through Windows' Print dialog.
- **Action buttons and quick reply** in notifications.
- **An external card reader (NFC)**, for Rav-Kav for example.
- **Bluetooth:** finding and pairing devices.
- **Wi-Fi:** joining a device's own network while you set it up.
- **Contacts and call log.**
- **Vulkan** for games.
- **The country** comes from Windows' settings.
- **Apps open in portrait** by default.

### Stability
- A shortcut used right after an install no longer gets stuck.
- Closing an app closes everything.
- **Report a problem** adds the log's error lines.
- Flutter apps no longer restart when the window is maximized.

<div dir="rtl">

## מה חדש ב-1.1

### תיקונים באפליקציות
תוקנו בעיות שמנעו מאפליקציות לעלות או לעבוד, בין השאר ב-AliExpress, ‏Dreamehome, ‏soundcore, ‏Google Chrome, ‏WhatsApp, כללית, Roborock, ‏Wolt, ‏Mi Fitness, הלוח העברי וספריא. בנוסף, הפקדת צ'ק עובדת עכשיו במזרחי טפחות ובבנק הפועלים.

### חדש
- **Windows Hello:** אפליקציות שמבקשות טביעת אצבע, זיהוי פנים או נעילת מסך.
- **קישורים מהמייל נפתחים באפליקציה:** דרך התוסף של Win.apk ל-Chrome.
- **חנויות של צד שלישי:** עוגן פליי (כבוי כברירת מחדל).
- **אזהרה** לפני שעותק ממפתח חתימה אחר מחליף אפליקציה מותקנת.
- **תמונה מקובץ** במקום המצלמה.
- **הדפסה** דרך חלון ההדפסה של Windows.
- **כפתורי פעולה ותשובה מהירה** בהתראות.
- **קורא כרטיסים חיצוני (NFC)**, למשל לרב-קו.
- **Bluetooth:** חיפוש מכשירים וצימוד.
- **Wi-Fi:** חיבור לרשת של מכשיר בזמן ההגדרה שלו.
- **אנשי קשר ויומן שיחות.**
- **Vulkan** למשחקים.
- **המדינה** נלקחת מההגדרות של Windows.
- **אפליקציות נפתחות לאורך** כברירת מחדל.

### יציבות
- **קיצור דרך** מיד אחרי התקנה כבר לא נתקע.
- **סגירת אפליקציה** סוגרת הכול.
- **"דיווח על בעיה"** מצרף את שורות השגיאה מהלוג.
- **אפליקציות Flutter** לא מתאתחלות מחדש כשמגדילים את החלון.

</div>

## Download
- **`Win.apk-Setup.exe`**: the installer (per user, no administrator rights). Recommended.
- **`Win.apk-windows-x64.zip`**: portable; unzip it and run `Win.apk.exe`.

## What it does
- **Apps as on a phone.** Apps run on Android 14's own app, view and graphics code, drawn on your graphics card.
- **A built-in Store.** Search Google Play's catalogue and install free apps from inside Win.apk.
- **Install any app file.** `.apk`, `.apkm`, `.xapk` and `.apks`, by double-click or drag and drop. A copy from another developer warns before it replaces an installed app.
- **ARM apps too.** Apps that ship only 64-bit ARM code are translated for your PC.
- **Your PC's hardware.** Webcam, microphone, location, Bluetooth, game controllers and your Windows folders. A picture file can stand in for the camera: a phone's photo of a cheque, for a bank's scanner.
- **Google services (experimental).** Google Play services and the Play Store, with a guided setup.
- **App links open in the app.** A sign-in link in an e-mail opens the app it belongs to, as on a phone, with Win.apk's Chrome extension, or from Settings > Links > Open a link.
- English and Hebrew, light and dark.

## Limitations
- Apps with only 32-bit ARM (`armeabi-v7a`) code do not run.
- No in-app purchases or Play Integrity; no sensors.
- No phone calls: caller-ID and dialer apps open, but no call reaches them.

[Getting started](https://github.com/israel2176/win.apk/blob/main/docs/getting-started.md) · [What works](https://github.com/israel2176/win.apk/blob/main/docs/APPS.md) · [User guide](https://github.com/israel2176/win.apk/blob/main/docs/USER_GUIDE.md) · [עברית](https://github.com/israel2176/win.apk/blob/main/README.he.md). Found a problem? Use **Report a problem** in Win.apk, or [open an issue](https://github.com/israel2176/win.apk/issues/new/choose).
