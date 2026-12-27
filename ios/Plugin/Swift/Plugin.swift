import Capacitor
import Foundation
import UIKit
import CoreLocation

// Avoids a bewildering type warning.
let null = Optional<Double>.none as Any

func formatLocation(
    _ location: CLLocation,
    stationary: Bool
) -> PluginCallResultData {
    var simulated = false;
    if #available(iOS 15, *) {
        // Prior to iOS 15, it was not possible to detect simulated locations.
        // But in general, it is very difficult to simulate locations on iOS in
        // production.
        if location.sourceInformation != nil {
            simulated = location.sourceInformation!.isSimulatedBySoftware;
        }
    }
    return [
        "latitude": location.coordinate.latitude,
        "longitude": location.coordinate.longitude,
        "accuracy": location.horizontalAccuracy,
        "altitude": location.altitude,
        "altitudeAccuracy": location.verticalAccuracy,
        "simulated": simulated,
        "stationary": stationary,
        "speed": location.speed < 0 ? null : location.speed,
        "bearing": location.course < 0 ? null : location.course,
        "time": NSNumber(
            value: Int(
                location.timestamp.timeIntervalSince1970 * 1000
            )
        ),
    ]
}

// Decides whether the device is moving or stationary. The device is stationary
// once it has remained within 'radius' metres of an anchor point for 'timeout'
// seconds, and is moving again as soon as a fix is certain to be outside of that
// circle. This mirrors StationaryDetector.java.
struct StationaryDetector {
    let radius: Double
    let timeout: TimeInterval
    private(set) var isStationary = false
    private(set) var anchor: CLLocation?
    private var anchorTime: TimeInterval = 0

    init(radius: Double, timeout: TimeInterval) {
        self.radius = radius
        self.timeout = timeout
    }

    // Times come from a monotonic clock. Returns true if the state changed.
    mutating func onFix(_ location: CLLocation, time: TimeInterval) -> Bool {
        // A negative accuracy means that the coordinates are invalid.
        if location.horizontalAccuracy < 0 {
            return false
        }
        // The accuracy is subtracted so that an imprecise fix, which may be
        // hundreds of metres away, is not mistaken for movement.
        if let anchor = anchor, (
            location.distance(from: anchor) - location.horizontalAccuracy
            <= radius
        ) {
            return onTick(time: time)
        }
        anchor = location
        anchorTime = time
        let changed = isStationary
        isStationary = false
        return changed
    }

    // Fixes stop arriving when the device is still, so the passage of time must
    // also be reported. Returns true if the state changed.
    mutating func onTick(time: TimeInterval) -> Bool {
        if anchor == nil || isStationary || time - anchorTime < timeout {
            return false
        }
        isStationary = true
        return true
    }

    // How long to wait before the next call to 'onTick'.
    func remaining(time: TimeInterval) -> TimeInterval {
        return anchor == nil ? timeout : max(0, anchorTime + timeout - time)
    }
}

// Scales the distance filter with speed, so that locations are reported at a
// similar rate whether the user is walking or driving. The speed is in metres
// per second, or negative if unknown. This mirrors DistanceFilter.java.
func scaleDistanceFilter(
    _ distance: Double,
    multiplier: Double,
    speed: Double
) -> Double {
    let scaled = distance * multiplier * (max(0, speed) / 5).rounded()
    return max(distance, min(1000, scaled))
}

// Unlike ProcessInfo.systemUptime, this clock does not pause during sleep.
func monotonicTime() -> TimeInterval {
    return Double(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) / 1e9
}

struct WatcherConfig {
    var stale = false
    var desiredAccuracy = kCLLocationAccuracyBest
    var distanceFilter = 0.0
    // Increases the distance filter with speed. Zero disables it.
    var elasticityMultiplier = 0.0
    // Fixes less accurate than this are not reported. Zero means no limit.
    var accuracyFilter = 0.0
    // In seconds. Zero disables the detection of stationary devices.
    var stationaryTimeout = 0.0
    var stationaryRadius = 100.0
}

// Regions outlive the app, so this prefix identifies those left behind.
let regionPrefix = "BackgroundGeolocation."

// How long to look for a precise location after the device seems to have left
// its resting place, and for a coarse one after the app is opened.
let departureCheckDuration: TimeInterval = 60
let foregroundCheckDuration: TimeInterval = 15

class Watcher {
    let callbackId: String
    let locationManager: CLLocationManager = CLLocationManager()
    private let created = Date()
    private let config: WatcherConfig
    // The flag is true if this is where the device came to rest.
    private let onReport: (CLLocation, Bool) -> Void
    private var isUpdatingLocation: Bool = false
    // Nil unless the detection of stationary devices is enabled.
    private var detector: StationaryDetector?
    private var timer: Timer?
    private var lastReported: CLLocation?
    // Monitored by iOS while the device is stationary. Nil otherwise.
    private var region: CLCircularRegion?
    // Whether iOS is trusted to report the departure, so that updates are kept
    // to a minimum.
    private var isResting = false
    // Whether GPS is being used to find out if a stationary device has left.
    private var isCheckingDeparture = false
    // Until when to wait for a precise location after a departure.
    private var departureDeadline: TimeInterval = 0
    init(
        _ id: String,
        config: WatcherConfig,
        onReport: @escaping (CLLocation, Bool) -> Void
    ) {
        callbackId = id
        self.config = config
        self.onReport = onReport
        if config.stationaryTimeout > 0 {
            detector = StationaryDetector(
                radius: config.stationaryRadius,
                timeout: config.stationaryTimeout
            )
        }
    }
    func start() {
        // Avoid unnecessary calls to startUpdatingLocation, which can
        // result in extraneous invocations of didFailWithError.
        if !isUpdatingLocation {
            configure()
            locationManager.startUpdatingLocation()
            isUpdatingLocation = true
        }
        updateMonitoring()
    }
    func stop() {
        stopMonitoring()
        timer?.invalidate()
        timer = nil
        if isUpdatingLocation {
            locationManager.stopUpdatingLocation()
            isUpdatingLocation = false
        }
    }
    // iOS only reports departures reliably under these conditions.
    private var canMonitor: Bool {
        if #available(iOS 14, *),
           locationManager.accuracyAuthorization != .fullAccuracy {
            return false
        }
        return (
            locationManager.allowsBackgroundLocationUpdates
            && CLLocationManager.authorizationStatus() == .authorizedAlways
            && CLLocationManager.isMonitoringAvailable(
                for: CLCircularRegion.self
            )
            && UIApplication.shared.backgroundRefreshStatus == .available
        )
    }
    // The conditions may change at any time.
    func updateMonitoring() {
        if region != nil && !canMonitor {
            stopMonitoring()
            configure()
        } else {
            startMonitoring()
        }
    }
    private func startMonitoring() {
        guard isUpdatingLocation, canMonitor, region == nil,
              let detector = detector, detector.isStationary,
              let anchor = detector.anchor else {
            return
        }
        let region = CLCircularRegion(
            center: anchor.coordinate,
            radius: min(
                config.stationaryRadius,
                locationManager.maximumRegionMonitoringDistance
            ),
            identifier: regionPrefix + callbackId
        )
        self.region = region
        locationManager.startMonitoring(for: region)
    }
    private func stopMonitoring() {
        if let region = region {
            locationManager.stopMonitoring(for: region)
        }
        region = nil
        isResting = false
        isCheckingDeparture = false
    }
    private func isMonitoring(_ region: CLRegion?) -> Bool {
        return (
            region != nil && region?.identifier == self.region?.identifier
        )
    }
    func onMonitoringStarted(_ region: CLRegion) {
        if isMonitoring(region) {
            locationManager.requestState(for: region)
        }
    }
    func onMonitoringFailed(_ region: CLRegion?) {
        if isMonitoring(region) {
            stopMonitoring()
            configure()
        }
    }
    // Called on request, and also whenever the boundary is crossed.
    func onRegionState(_ state: CLRegionState, for region: CLRegion) {
        guard isMonitoring(region) else {
            return
        }
        // iOS must be sure that the device is inside, because otherwise it might
        // never cross the boundary.
        if state == .inside && !isResting && timer == nil && canMonitor {
            isResting = true
            configure()
        } else if state == .outside && isResting {
            check(departure: true)
        }
    }
    // The app was opened, which is a chance to notice a departure that iOS did
    // not report.
    func onForeground() {
        if isResting {
            check(departure: false)
        }
    }
    // Obtains better locations for a while. If the device turns out to have left
    // then 'onLocation' takes over, otherwise it goes back to rest.
    private func check(departure: Bool) {
        isResting = false
        isCheckingDeparture = departure
        configure()
        timer = Timer.scheduledTimer(
            withTimeInterval: (
                departure ? departureCheckDuration : foregroundCheckDuration
            ),
            repeats: false
        ) { [weak self] _ in
            guard let self = self else {
                return
            }
            self.timer = nil
            self.isCheckingDeparture = false
            self.configure()
            self.requestState()
        }
    }
    private func requestState() {
        if let region = region, !isResting, timer == nil {
            locationManager.requestState(for: region)
        }
    }
    func onLocation(_ location: CLLocation) {
        // A location may be delivered just after updates were stopped.
        if !isUpdatingLocation {
            return
        }
        let wasSavingPower = isSavingPower
        // Coarse fixes are good enough to notice that the device has moved away,
        // even if they are too inaccurate to be reported.
        let changed = (
            detector?.onFix(location, time: monotonicTime()) == true
        )
        if changed {
            onStationaryChanged()
        } else {
            requestState()
        }
        scheduleTick()
        // Fixes obtained in power saving mode are never reported.
        if wasSavingPower || !isValid(location) {
            return
        }
        // GPS takes a while to start. In the meantime, estimated positions would
        // put the beginning of the journey in the wrong place.
        if monotonicTime() < departureDeadline {
            if location.horizontalAccuracy > max(
                config.desiredAccuracy,
                kCLLocationAccuracyHundredMeters
            ) {
                return
            }
            departureDeadline = 0
        }
        // The timeout may elapse on the arrival of a fix, rather than in 'onTick'.
        if changed && detector?.isStationary == true {
            report(location, stationary: true)
        } else if detector?.isStationary != true && isFarEnough(location) {
            report(location, stationary: false)
        }
    }
    private func onStationaryChanged() {
        timer?.invalidate()
        timer = nil
        stopMonitoring()
        configure()
        if detector?.isStationary == true {
            departureDeadline = 0
            startMonitoring()
        } else {
            departureDeadline = monotonicTime() + departureCheckDuration
        }
    }
    private func report(_ location: CLLocation, stationary: Bool) {
        lastReported = location
        onReport(location, stationary)
    }
    private func isValid(_ location: CLLocation) -> Bool {
        return (
            (config.stale || location.timestamp >= created)
            && (
                config.accuracyFilter <= 0
                || (0...config.accuracyFilter).contains(
                    location.horizontalAccuracy
                )
            )
        )
    }
    // Whether the distance filter is applied by this class, rather than by the
    // location manager. The manager would measure the distance from fixes that
    // were not reported, and hide movement from the detector.
    private var filtersDistance: Bool {
        return (
            detector != nil
            || config.elasticityMultiplier > 0
            || config.accuracyFilter > 0
        )
    }
    private func isFarEnough(_ location: CLLocation) -> Bool {
        guard filtersDistance, let lastReported = lastReported else {
            return true
        }
        // An imprecise fix must be further away than its own error, otherwise it
        // would be mistaken for movement.
        return location.distance(from: lastReported) >= max(
            location.horizontalAccuracy,
            scaleDistanceFilter(
                config.distanceFilter,
                multiplier: config.elasticityMultiplier,
                speed: location.speed
            )
        )
    }
    private var isSavingPower: Bool {
        return detector?.isStationary == true && !isCheckingDeparture
    }
    private func configure() {
        if let detector = detector, isSavingPower {
            // GPS is not needed for this accuracy. Updates are never stopped
            // altogether, not even while iOS monitors the region: iOS would
            // suspend the app and, if they were started again in the background,
            // do so again 10 seconds later.
            if isResting {
                locationManager.desiredAccuracy = (
                    kCLLocationAccuracyThreeKilometers
                )
                locationManager.distanceFilter = CLLocationDistanceMax
                return
            }
            locationManager.desiredAccuracy = max(
                config.desiredAccuracy,
                kCLLocationAccuracyHundredMeters
            )
            locationManager.distanceFilter = detector.radius / 2
        } else {
            locationManager.desiredAccuracy = config.desiredAccuracy
            // It appears that setting distanceFilter to 0 can prevent
            // subsequent location updates. See issue #88.
            locationManager.distanceFilter = (
                filtersDistance || config.distanceFilter <= 0
                ? kCLDistanceFilterNone
                : config.distanceFilter
            )
        }
    }
    private func scheduleTick() {
        guard timer == nil, let detector = detector, !detector.isStationary else {
            return
        }
        timer = Timer.scheduledTimer(
            withTimeInterval: max(1, detector.remaining(time: monotonicTime())),
            repeats: false
        ) { [weak self] _ in
            self?.timer = nil
            self?.onTick()
        }
    }
    private func onTick() {
        if detector?.onTick(time: monotonicTime()) == true {
            // The distance filter may have withheld the place where the device
            // came to rest. Even if it did not, the app must learn that this is
            // the last location for a while.
            if let location = locationManager.location, isValid(location) {
                report(location, stationary: true)
            }
            onStationaryChanged()
        }
        scheduleTick()
    }
}

@objc(BackgroundGeolocation)
public class BackgroundGeolocation: CAPPlugin,
                                    CAPBridgedPlugin,
                                    CLLocationManagerDelegate {
    private var watchers = [Watcher]()
    public let identifier = "BackgroundGeolocation"
    public let jsName = "BackgroundGeolocation"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "addWatcher", returnType: CAPPluginReturnCallback),
        CAPPluginMethod(name: "removeWatcher", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "openSettings", returnType: CAPPluginReturnPromise)
    ]

    @objc public override func load() {
        UIDevice.current.isBatteryMonitoringEnabled = true
        DispatchQueue.main.async {
            // The app may have been terminated while the device was stationary.
            let manager = CLLocationManager()
            for region in manager.monitoredRegions where (
                region.identifier.hasPrefix(regionPrefix)
            ) {
                manager.stopMonitoring(for: region)
            }
        }
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(onForeground),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(onBackgroundRefreshChange),
            name: UIApplication.backgroundRefreshStatusDidChangeNotification,
            object: nil
        )
    }

    @objc private func onBackgroundRefreshChange() {
        for watcher in watchers {
            watcher.updateMonitoring()
        }
    }

    @objc private func onForeground() {
        for watcher in watchers {
            watcher.onForeground()
        }
    }

    @objc func addWatcher(_ call: CAPPluginCall) {
        call.keepAlive = true

        // CLLocationManager requires main thread
        DispatchQueue.main.async {
            let background = call.getString("backgroundMessage") != nil
            let externalPower = [
                .full,
                .charging
            ].contains(UIDevice.current.batteryState)
            var config = WatcherConfig()
            config.stale = call.getBool("stale") ?? config.stale
            switch call.getString("desiredAccuracy") {
            case "high":
                config.desiredAccuracy = kCLLocationAccuracyNearestTenMeters
            case "balanced":
                config.desiredAccuracy = kCLLocationAccuracyHundredMeters
            case "low":
                config.desiredAccuracy = kCLLocationAccuracyKilometer
            default:
                config.desiredAccuracy = (
                    externalPower
                    ? kCLLocationAccuracyBestForNavigation
                    : kCLLocationAccuracyBest
                )
            }
            config.distanceFilter = (
                call.getDouble("distanceFilter") ?? config.distanceFilter
            )
            config.elasticityMultiplier = (
                call.getDouble("elasticityMultiplier")
                ?? config.elasticityMultiplier
            )
            config.accuracyFilter = (
                call.getDouble("accuracyFilter") ?? config.accuracyFilter
            )
            config.stationaryTimeout = (
                call.getDouble("stationaryTimeout") ?? 0
            ) / 1000
            config.stationaryRadius = max(
                25,
                call.getDouble("stationaryRadius") ?? config.stationaryRadius
            )
            let callbackId: String = call.callbackId
            let watcher = Watcher(
                callbackId,
                config: config
            ) { [weak self = self] location, stationary in
                self?.bridge?.savedCall(withID: callbackId)?.resolve(
                    formatLocation(location, stationary: stationary)
                )
            }
            let manager = watcher.locationManager
            manager.delegate = self
            manager.allowsBackgroundLocationUpdates = background
            manager.showsBackgroundLocationIndicator = background
            manager.pausesLocationUpdatesAutomatically = false
            self.watchers.append(watcher)
            if call.getBool("requestPermissions") != false {
                let status = CLLocationManager.authorizationStatus()
                if [
                    .notDetermined,
                    .denied,
                    .restricted,
                ].contains(status) {
                    return (
                        background
                        ? manager.requestAlwaysAuthorization()
                        : manager.requestWhenInUseAuthorization()
                    )
                }
                if (
                    background && status == .authorizedWhenInUse
                ) {
                    // Attempt to escalate.
                    manager.requestAlwaysAuthorization()
                }
            }
            return watcher.start()
        }
    }

    @objc func removeWatcher(_ call: CAPPluginCall) {
        // CLLocationManager requires main thread
        DispatchQueue.main.async {
            if let callbackId = call.getString("id") {
                if let index = self.watchers.firstIndex(
                    where: { $0.callbackId == callbackId }
                ) {
                    self.watchers[index].stop()
                    self.watchers.remove(at: index)
                }
                if let savedCall = self.bridge?.savedCall(withID: callbackId) {
                    self.bridge?.releaseCall(savedCall)
                }
                return call.resolve()
            }
            return call.reject("No callback ID")
        }
    }

    @objc func openSettings(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            guard let settingsUrl = URL(
                string: UIApplication.openSettingsURLString
            ) else {
                return call.reject("No link to settings available")
            }

            if UIApplication.shared.canOpenURL(settingsUrl) {
                UIApplication.shared.open(settingsUrl, completionHandler: {
                    (success) in
                    if (success) {
                        return call.resolve()
                    } else {
                        return call.reject("Failed to open settings")
                    }
                })
            } else {
                return call.reject("Cannot open settings")
            }
        }
    }

    public func locationManager(
        _ manager: CLLocationManager,
        didFailWithError error: Error
    ) {
        if let watcher = self.watchers.first(
            where: { $0.locationManager == manager }
        ) {
            if let call = self.bridge?.savedCall(withID: watcher.callbackId) {
                if let clErr = error as? CLError {
                    if clErr.code == .locationUnknown {
                        // This error is sometimes sent by the manager if
                        // it cannot get a fix immediately.
                        return
                    } else if (clErr.code == .denied) {
                        watcher.stop()
                        return call.reject(
                            "Permission denied.",
                            "NOT_AUTHORIZED"
                        )
                    }
                }
                return call.reject(error.localizedDescription, nil, error)
            }
        }
    }

    public func locationManager(
        _ manager: CLLocationManager,
        didUpdateLocations locations: [CLLocation]
    ) {
        if let location = locations.last {
            if let watcher = self.watchers.first(
                where: { $0.locationManager == manager }
            ) {
                watcher.onLocation(location)
            }
        }
    }

    // Region events are sent to every location manager in the app, so watchers
    // recognise them by the region.
    public func locationManager(
        _ manager: CLLocationManager,
        didStartMonitoringFor region: CLRegion
    ) {
        for watcher in watchers {
            watcher.onMonitoringStarted(region)
        }
    }

    public func locationManager(
        _ manager: CLLocationManager,
        monitoringDidFailFor region: CLRegion?,
        withError error: Error
    ) {
        for watcher in watchers {
            watcher.onMonitoringFailed(region)
        }
    }

    public func locationManager(
        _ manager: CLLocationManager,
        didDetermineState state: CLRegionState,
        for region: CLRegion
    ) {
        for watcher in watchers {
            watcher.onRegionState(state, for: region)
        }
    }

    public func locationManager(
        _ manager: CLLocationManager,
        didChangeAuthorization status: CLAuthorizationStatus
    ) {
        // If this method is called before the user decides on a permission, as
        // it is on iOS 14 when the permissions dialog is presented, we ignore
        // it.
        if status != .notDetermined {
            if let watcher = self.watchers.first(
                where: { $0.locationManager == manager }
            ) {
                return watcher.start()
            }
        }
    }
}

