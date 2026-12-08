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
1. Open the **Actions** tab of this repository. "Build app" runs on every change and takes about 5 minutes.
2. When it shows a green tick, open the run and download **LC200-Car-Computer-app** at the bottom.
3. Copy the zip to the S10e, open it in **My Files**, and tap `app-debug.apk` to install. Allow "install unknown apps" for My Files when asked.

## Getting the offline map and bump data

1. In **Actions**, choose **Make map data → Run workflow**. Wait for both parts to finish.
2. Download **tanzania-map** and **places-csv**. Unzip them and copy `tanzania.map` and `places.csv` to the S10e (e.g. the Download folder).
3. In the app, tap **Setup → Load offline map** and choose `tanzania.map`, then **Setup → Load speed bumps, schools and towns** and choose `places.csv`.

You only need to do this once, and again whenever you want fresher map data.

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
