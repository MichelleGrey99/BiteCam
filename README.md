# BiteCam

A simple fishing camera for tripod phones. Arm it, put the phone on the tripod, and press your Bluetooth remote any time. It records even when the screen is off, and with pre-roll on it saves the 10 seconds *before* you pressed, so you catch the bite.

## What it does

| | |
|---|---|
| **ARM / DISARM** | One big button. While armed, every remote press starts or stops a clip, with the screen on or off. |
| **Pre-roll** | Keeps the last 10 s in memory, so each clip starts 10 s before your press. You can switch it off in Settings to save battery. |
| **Signals** | Start: 1 beep + 1 flash. Stop: 2 beeps + 2 flashes. You can switch each one off. |
| **Two setups** | *Landscape · 4K* or *Portrait · 1080p*. You pick it once per phone. |
| **Portrait copy** | Every landscape clip also gets a 9:16 portrait version (`…_portrait.mp4`) cut from the middle of the picture. It's made in the background just after the clip saves. You can switch it off in Settings. |
| **Zoom & light** | Use the slider or pinch on the picture. **1×** resets the zoom. The ⚡ button turns the light on or off. |
| **DJI Mic Mini 2** | When the receiver is plugged in, the app shows **DJI mic** in green and records from it automatically. |
| **Updates** | The ⬇ button checks GitHub for a newer version, then downloads and installs it. |

Clips save to the **Camera** album (DCIM/Camera), next to your normal videos.

---

## 1. Put it on GitHub (one time)

1. On github.com, create a **new public repository** called `BiteCam`.
   (It must be public, or the in-app Update button can't see new versions.)
2. Click **"uploading an existing file"** and drag in **everything inside this folder**. The upload must include:
   - `app/` (with `bitecam.jks` inside it)
   - `.github/workflows/build.yml`
   - `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`
3. Click **Commit changes**.

> **If the `.github` folder doesn't upload** (computers often hide folders that start with a dot):
> click **Add file → Create new file**, type `.github/workflows/build.yml` as the name, paste in the contents of that file, and commit.

## 2. Get the app

1. Open the **Actions** tab. A build called *Build BiteCam* starts by itself and takes about 5 minutes.
2. When it has a green tick, open the **Releases** section on the repo's main page.
3. On each phone, download `BiteCam-v1.0.X.apk` and open it. Allow *Install unknown apps* if the phone asks.

Every time you change something and commit, GitHub builds a new version. On the phones, tap **⬇** to update. The app keeps your settings.

## 3. Set up each phone (one time)

1. Open BiteCam and choose **Landscape · 4K** (your phone) or **Portrait · 1080p** (your wife's phone).
2. Allow camera, microphone and notifications.
3. When the app asks, tap **Allow** on *Keep BiteCam running all day*.
4. **Samsung only:** go to Settings → Battery → Background usage limits and make sure BiteCam is **not** on *Sleeping apps* or *Deep sleeping apps*. Add it to **Never auto sleeping apps**.
5. Pair your Bluetooth remote as normal.

## 4. Test it before you go fishing (2 minutes)

1. Tap **ARM**.
2. Press the power button so the screen goes off.
3. Press the remote. You should hear 1 beep and see the light flash.
4. Wait 5 seconds, then press again. You should hear 2 beeps and see 2 flashes.
5. Open the Gallery and check that the clip is in **Camera** (or Recents), about 15 seconds long (10 s of pre-roll + 5 s).

**If nothing happens with the screen off:** open Settings in the app and turn on **Black-screen mode**. The screen then stays awake but goes fully black, and the remote always works. It uses a little more battery.

---

## Battery: please read

- **Pre-roll ON:** the camera runs non-stop while armed, because that's the only way to have the 10 seconds before a press. At 4K this uses a lot of battery and makes the phone warm. **For 8–12 hours, plan on a power bank plugged in**, and keep the phone out of direct sun.
- **Pre-roll OFF:** while armed, the camera is off and the app just waits for the button. This is far lighter on battery. The trade-off is that recording starts about 1 second *after* the press.
- The top bar shows battery level and how many hours of video still fit on the phone.

## Good to know

- The beep comes from the phone's **alarm** volume. If it's too quiet, turn up the alarm volume.
- The start flash shows up in the clip about 10 seconds in, which is a handy marker for where you pressed.
- If another app takes the camera, BiteCam keeps trying to get it back. If you were recording, it starts a new clip when the camera returns.
- The signing key (`app/bitecam.jks`) is in the repo so that every new version installs over the old one. Don't delete it.
