# Background Geolocation
A Capacitor plugin that lets you receive geolocation updates even while the app is backgrounded. Only iOS and Android platforms are supported.

This is a fork of [@capacitor-community/background-geolocation](https://github.com/capacitor-community/background-geolocation), maintained by [GMAO CLOUD](https://gmao.cloud). It adds options to [save power](#saving-power), most notably by not using GPS while the device is stationary. It is a drop-in replacement: the package name and the API are the same, and the new options are disabled by default.

## Usage

```javascript
import {registerPlugin} from "@capacitor/core";
const BackgroundGeolocation = registerPlugin("BackgroundGeolocation");

// To start listening for changes in the device's location, add a new watcher.
// You do this by calling 'addWatcher' with an options object and a callback. A
// Promise is returned, which resolves to the callback ID used to remove the
// watcher in the future. The callback will be called every time a new location
// is available. Watchers can not be paused, only removed. Multiple watchers may
// exist simultaneously.
BackgroundGeolocation.addWatcher(
    {
        // If the "backgroundMessage" option is defined, the watcher will
        // provide location updates whether the app is in the background or the
        // foreground. If it is not defined, location updates are only
        // guaranteed in the foreground. This is true on both platforms.

        // On Android, a notification must be shown to continue receiving
        // location updates in the background. This option specifies the text of
        // that notification.
        backgroundMessage: "Cancel to prevent battery drain.",

        // The title of the notification mentioned above. Defaults to "Using
        // your location".
        backgroundTitle: "Tracking You.",
        
        // Whether permissions should be requested from the user automatically,
        // if they are not already granted. Defaults to "true".
        requestPermissions: true,

        // If "true", stale locations may be delivered while the device
        // obtains a GPS fix. You are responsible for checking the "time"
        // property. If "false", locations are guaranteed to be up to date.
        // Defaults to "false".
        stale: false,

        // The minimum number of metres between subsequent locations. Defaults
        // to 0.
        distanceFilter: 50
    },
    function callback(location, error) {
        if (error) {
            if (error.code === "NOT_AUTHORIZED") {
                if (window.confirm(
                    "This app needs your location, " +
                    "but does not have permission.\n\n" +
                    "Open settings now?"
                )) {
                    // It can be useful to direct the user to their device's
                    // settings when location permissions have been denied. The
                    // plugin provides the 'openSettings' method to do exactly
                    // this.
                    BackgroundGeolocation.openSettings();
                }
            }
            return console.error(error);
        }

        return console.log(location);
    }
).then(function after_the_watcher_has_been_added(watcher_id) {
    // When a watcher is no longer needed, it should be removed by calling
    // 'removeWatcher' with an object containing its ID.
    BackgroundGeolocation.removeWatcher({
        id: watcher_id
    });
});

// The location object.
{
    // Longitude in degrees.
    longitude: 131.723423719132,
    // Latitude in degrees.
    latitude: -22.40106297456,
    // Radius of horizontal uncertainty in metres, with 68% confidence.
    accuracy: 11,
    // Metres above sea level (or null).
    altitude: 65,
    // Vertical uncertainty in metres, with 68% confidence (or null).
    altitudeAccuracy: 4,
    // Deviation from true north in degrees (or null).
    bearing: 159.60000610351562,
    // True if the location was simulated by software, rather than GPS.
    simulated: false,
    // True if this is where the device came to rest. See "Stationary devices".
    stationary: false,
    // Speed in metres per second (or null).
    speed: 23.51068878173828,
    // Time the location was produced, in milliseconds since the unix epoch.
    time: 1562731602000
}

// If you just want the current location, try something like this. The longer
// the timeout, the more accurate the guess will be. I wouldn't go below about
// 100ms.
function guess_location(callback, timeout) {
    let last_location;
    BackgroundGeolocation.addWatcher(
        {
            requestPermissions: false,
            stale: true
        },
        function (location) {
            last_location = location || undefined;
        }
    ).then(function (id) {
        setTimeout(function () {
            callback(last_location);
            Plugins.BackgroundGeolocation.removeWatcher({id});
        }, timeout);
    });
}
```

### Typescript support

```typescript
import {BackgroundGeolocationPlugin} from "@capacitor-community/background-geolocation";
const BackgroundGeolocation = registerPlugin<BackgroundGeolocationPlugin>("BackgroundGeolocation");
```

## Installation

Install the branch for your version of Capacitor:

| Capacitor | Branch                      | Minimum Android | Minimum iOS |
|-----------|-----------------------------|-----------------|-------------|
| v9        | `feature/battery-saving-v9` | 8 (API 26)      | 16          |
| v3 to v8  | `feature/battery-saving`    | 7 (API 24)      | As required by Capacitor |

Both branches have the same features. They are built against Capacitor v9 and v8. Earlier versions should work, but have not been tested with this fork.

```sh
# Capacitor v9
npm install "github:GMAO-CLOUD/capacitor-background-geolocation#feature/battery-saving-v9"

# Capacitor v3 to v8
npm install "github:GMAO-CLOUD/capacitor-background-geolocation#feature/battery-saving"

npx cap sync
```

For reproducible builds, replace the name of the branch with a commit hash.

On Android, `play-services-location` must be version 21 or later. This only matters if your app overrides `playServicesLocationVersion`.

### iOS
Add the following keys to `Info.plist.`:

```xml
<dict>
  ...
  <key>NSLocationWhenInUseUsageDescription</key>
  <string>We need to track your location</string>
  <key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
  <string>We need to track your location while your device is locked.</string>
  <key>UIBackgroundModes</key>
  <array>
    <string>location</string>
  </array>
  ...
</dict>
```

### Android

Set the the `android.useLegacyBridge` option to `true` in your Capacitor configuration. This prevents location updates halting after 5 minutes in the background. See https://capacitorjs.com/docs/config and https://github.com/capacitor-community/background-geolocation/issues/89.

On Android 13+, the app needs the `POST_NOTIFICATIONS` runtime permission to show the persistent notification informing the user that their location is being used in the background. You may need to [request this permission](https://developer.android.com/develop/ui/views/notifications/notification-permission) from the user, this can be accomplished [using the `@capacitor/local-notifications` plugin](https://capacitorjs.com/docs/apis/local-notifications#checkpermissions).

If your app forwards location updates to a server in real time, be aware that after 5 minutes in the background Android will throttle HTTP requests initiated from the WebView. The solution is to use a native HTTP plugin such as [CapacitorHttp](https://capacitorjs.com/docs/apis/http). See https://github.com/capacitor-community/background-geolocation/issues/14.

Configration specific to Android can be made in `strings.xml`:
```xml
<resources>
    <!--
        The channel name for the background notification. This will be visible
        when the user presses & holds the notification. It defaults to
        "Background Tracking".
    -->
    <string name="capacitor_background_geolocation_notification_channel_name">
        Background Tracking
    </string>

    <!--
        The icon to use for the background notification. Note the absence of a
        leading "@". It defaults to "mipmap/ic_launcher", the app's launch icon.

        If a raster image is used to generate the icon (as opposed to a vector
        image), it must have a transparent background. To make sure your image
        is compatible, select "Notification Icons" as the Icon Type when
        creating the image asset in Android Studio.

        An incompatible image asset will cause the notification to misbehave in
        a few telling ways, even if the icon appears correctly:

          - The notification may be dismissable by the user when it should not
            be.
          - Tapping the notification may open the settings, not the app.
          - The notification text may be incorrect.
    -->
    <string name="capacitor_background_geolocation_notification_icon">
        drawable/ic_tracking
    </string>

    <!--
        The color of the notification as a string parseable by
        android.graphics.Color.parseColor. Optional.
    -->
    <string name="capacitor_background_geolocation_notification_color">
        yellow
    </string>
</resources>

```

## Saving power

By default, the plugin obtains the most precise location available as often as possible, which drains the battery. `distanceFilter` reduces how many locations are reported, but not how often GPS is used. These options do more:

| Option                 | Default  | Platform | Description |
|------------------------|----------|----------|-------------|
| `desiredAccuracy`      | `"best"` | Both     | `"best"`, `"high"` (about 10 m, same as `"best"` on Android), `"balanced"` (about 100 m) or `"low"` (kilometres). |
| `interval`             | `1000`   | Android  | How often to obtain a location, in milliseconds. |
| `stationaryTimeout`    | `0`      | Both     | Save power after this many milliseconds in the same place. Zero disables it. |
| `stationaryRadius`     | `100`    | Both     | How far the device must move, in metres, before normal updates resume. At least 25. |
| `stationaryInterval`   | `120000` | Android  | How often to check whether a stationary device has moved, in milliseconds. |
| `accuracyFilter`       | `0`      | Both     | Discard locations whose accuracy is worse than this many metres. Zero disables it. |
| `elasticityMultiplier` | `0`      | Both     | Increase `distanceFilter` with speed. Zero disables it. |

This is a reasonable starting point for tracking someone who drives between places of work:

```javascript
BackgroundGeolocation.addWatcher(
    {
        backgroundTitle: "Tracking You.",
        backgroundMessage: "Cancel to prevent battery drain.",
        distanceFilter: 100,
        desiredAccuracy: "high",
        accuracyFilter: 200,
        interval: 15000,
        stationaryTimeout: 300000
    },
    callback
);
```

### Stationary devices

When the device has remained within `stationaryRadius` for `stationaryTimeout`:

1. The place where it came to rest is reported, even if it is closer than `distanceFilter` to the previous location. Its `stationary` property is `true`. If your app queues locations, send them now, because no more will arrive until the device moves away.
2. GPS is no longer requested. The device's position is estimated from Wi-Fi and cell towers instead, and is not reported.
3. Once the device is certain to have left the circle, normal updates resume.

On Android, the estimated position is checked every `stationaryInterval`. Because it may be unavailable, for example without network coverage, a single fix is also requested with the usual accuracy, for 20 seconds at most: soon after motion is sensed or, on devices without a significant motion sensor, every `stationaryInterval` (every minute at most). On iOS, updates continue at a lower accuracy because the app would be suspended if they stopped. With the "Always" permission, precise location and Background App Refresh, iOS also monitors the circle, so the accuracy is reduced to a minimum and GPS is used for up to a minute to confirm each departure. The iOS 27 simulator can not monitor circles.

No additional permissions are required. The price is that the beginning of each journey is not recorded: at least `stationaryRadius`, and more where the estimated position is imprecise.

### Elastic distance filter

`distanceFilter` is multiplied by `elasticityMultiplier` for every 5 metres per second of speed, up to 1000 metres. It never falls below `distanceFilter`. With a `distanceFilter` of 100 and a multiplier of 1:

| Speed    | Distance between locations |
|----------|----------------------------|
| 5 km/h   | 100 m |
| 50 km/h  | 300 m |
| 110 km/h | 600 m |

This does not reduce the use of GPS, but it does reduce the work that your app has to do.

When any of the power saving options is set, a location must also be further from the previous one than its own `accuracy`, so that imprecise locations are not mistaken for movement.

### Acknowledgements

The stationary mode and the elastic distance filter are inspired by [mauron85/cordova-plugin-background-geolocation](https://github.com/mauron85/cordova-plugin-background-geolocation) and by the public documentation of [Transistor Software](https://docs.transistorsoft.com/help/philosophy/). They are independent implementations, and this project is not affiliated with either.

## Changelog

### Unreleased
- Add the `desiredAccuracy`, `accuracyFilter`, `interval`,
  `elasticityMultiplier`, `stationaryTimeout`, `stationaryRadius` and
  `stationaryInterval` options.
- Add the `stationary` property to locations.
- On Android, `play-services-location` v21 is now the minimum.

### v2.0.0
- BREAKING: Requires Capacitor v9. Use v1 for Capacitor v3 to v8.
- BREAKING: The minimum supported iOS version is now 16, and the minimum Android SDK is now 26.
- Add support for Capacitor v9.

### v1.2.27
- Add support for Capacitor v8.

### v1.2.26
- Add support for Swift Package Manager (SPM).

### v1.2.25
- Add support for Capacitor v7.

### v1.2.24
- Avoid crash introduced in v1.2.23.

### v1.2.23
- Perhaps make location updates more persistent on Android, see #137.

### v1.2.22
- Avoid interfering with safe area insets on Android

### v1.2.21
- Customize the notification color on Android.

### v1.2.19
- Fix a bug preventing the foreground service starting on Android.

### v1.2.18
- Always show the notification when a background watcher exists, improving the reliability of location updates on Android.

### v1.2.17
- Add support for Capacitor v6.

### v1.2.16
- Fix background location updates for Android 14.

### v1.2.14
- Add support for Capacitor v5.

### v1.2.3
- Add support for Capacitor v4.

### v1.2.2
- Prevent location updates from halting on iOS due to extended inactivity.

### v1.2.1
- Fix background location updates for some devices running Android 12.

### v1.2.0
- On iOS, the status bar now turns blue whilst the location is being watched in the background. This provides the user a straightforward way to return to the app.

### v1.0.4
- Add the `ACCESS_COARSE_LOCATION` permission. This is required for apps that target Android 12 (API level 31). A preceeding example shows how to add this permission to your app's manifest.

### v1.0.0
- BREAKING: `addWatcher` now returns a Promise that resolves to the callback ID, rather than the callback ID itself.
- BREAKING: The plugin is imported via Capacitor's `registerPlugin` function, rather than from the `Plugins` object.
- BREAKING: Drops support for iOS v11 and Capacitor v2.
- Add support for Capacitor v3.
