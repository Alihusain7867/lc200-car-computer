# LC200 Car Computer (version 1)

An offline Android app for the 2011 Land Cruiser 200, made for a Galaxy S10e on the dashboard.

## Screen
A night-friendly instrument cluster: a large speed gauge (RPM as the thin outer ring, an ochre notch at the 50 km/h town limit), four tiles (coolant, battery, fuel now, range) with green, ochre or red status strips, the offline map, and warnings shaped like road signs over the map.

## What it does
- Engine readings from the Vgate iCar Pro 2S: speed, RPM, coolant, battery voltage, fuel use, fuel trim, fault codes
- Spoken alarms: overheating, battery not charging, low battery, lean or rich engine (possible bad fuel), fault codes
- Fuel range since your last fill-up (press **Full tank** at each fill)
- Offline map of Tanzania with your position
- Feels bumps with the phone's motion sensor, saves them, and warns you before them next time
- Warns before speed bumps already marked in OpenStreetMap, near schools, and when speeding in towns
- Saves a trip log (time, GPS, speed, engine data) for matching dashcam footage later

Everything runs without internet. The app does not even ask for internet permission.

## Getting the app onto the S10e
1. On the S10e, open **github.com/Alihusain7867/lc200-car-computer/releases** in the browser.
2. Under **LC200 Car Computer (latest)**, tap **LC200-Car-Computer.apk** to download it, then open it to install. Allow "install unknown apps" for the browser when asked.
3. Every change to the code builds a new version there automatically (about 3 minutes). Installing it over the old one keeps your saved bumps and settings.

## Getting the offline map and bump data
1. In the **Actions** tab, choose **Make map data → Run workflow** (only needed once, or when you want fresher maps).
2. When it finishes, the Releases page has **Map data for Tanzania** with `tanzania.map` and `places.csv`. Download both on the S10e.
3. In the app, tap **Setup → Load offline map** and choose `tanzania.map`, then **Setup → Load speed bumps, schools and towns** and choose `places.csv`.

## First drive
1. Plug the iCar into the OBD port (under the dashboard, driver's side), ignition on.
2. Tap **OBD** and pick the iCar from the list. The app remembers it and reconnects by itself next time.
3. Allow location and Bluetooth permissions when asked.
4. Fill up and tap **Full tank** so the range starts counting.
5. Mount the S10e firmly. A wobbly holder makes the bump detector log false bumps.

## Files on the phone
- Trip logs: `Android/data/tz.lc200.carcomputer/files/trips/` (reach them by connecting the phone to a computer)
- Your bump map is stored inside the app and kept when the app is updated.

## Known limits of version 1
- Fuel range assumes a full tank at the last **Full tank** press and needs the OBD connected while driving.
- The bump detector's sensitivity is fixed for now; it may need tuning after your first trips.
- The app must stay open on screen while driving.
- Gearbox temperature and misfire counters need Toyota-specific commands; planned for a later update.
