package com.backend.iniato.services;

import com.backend.iniato.dto.*;
import com.backend.iniato.entity.*;
import com.backend.iniato.enums.RidePassengerStatus;
import com.backend.iniato.enums.RideStatus;
import com.backend.iniato.enums.VehicleType;
import com.backend.iniato.repo.*;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.Point;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class RideService {

    private final RideRepository rideRepository;
    private final UserRepository userRepository;
    private final RideRequestRepository rideRequestRepository;
    private final RouteRepository routeRepository;
    private final RidePassengerRepository ridePassengerRepository;
    private final PassengerProfileRepository passengerProfileRepository;
    private final DriverProfileRepository driverProfileRepository;
    private final DriverLocationGeoRepository driverLocationGeoRepository;
    private final DriverLocationRepository driverLocationRepository;
    private final NotificationService notificationService;
    private final FareCalculationService fareCalculationService;
    private final PlatformFeeService platformFeeService;
    private final RideSettlementService rideSettlementService;
    private final DriverDuesService driverDuesService;
    private final UserLookupService userLookupService;
    private static final int SRID = 4326;
    private final GeometryFactory geometryFactory = new GeometryFactory(new PrecisionModel(), SRID);

    /** Max angular difference (degrees) allowed between route and passenger direction vectors. */
    private static final double MAX_DIRECTION_ANGLE_DEG = 60.0;
    /** Max perpendicular distance (metres) of passenger pickup from route corridor. */
    private static final double MAX_CORRIDOR_DEVIATION_METERS = 1500.0;
    private static final double METERS_PER_DEGREE = 111_000.0;

    @Autowired
    public RideService(RideRepository rideRepository,
                       UserRepository userRepository,
                       RideRequestRepository rideRequestRepository,
                       RouteRepository routeRepository,
                       RidePassengerRepository ridePassengerRepository,
                       PassengerProfileRepository passengerProfileRepository,
                       DriverProfileRepository driverProfileRepository,
                       DriverLocationGeoRepository driverLocationGeoRepository,
                       DriverLocationRepository driverLocationRepository,
                       NotificationService notificationService,
                       FareCalculationService fareCalculationService,
                       PlatformFeeService platformFeeService,
                       RideSettlementService rideSettlementService,
                       DriverDuesService driverDuesService,
                       UserLookupService userLookupService) {
        this.rideSettlementService = rideSettlementService;
        this.driverDuesService = driverDuesService;
        this.userLookupService = userLookupService;
        this.rideRepository = rideRepository;
        this.userRepository = userRepository;
        this.rideRequestRepository = rideRequestRepository;
        this.routeRepository = routeRepository;
        this.ridePassengerRepository = ridePassengerRepository;
        this.passengerProfileRepository = passengerProfileRepository;
        this.driverProfileRepository = driverProfileRepository;
        this.driverLocationGeoRepository = driverLocationGeoRepository;
        this.driverLocationRepository = driverLocationRepository;
        this.notificationService = notificationService;
        this.fareCalculationService = fareCalculationService;
        this.platformFeeService = platformFeeService;
    }

    /**
     * The authenticated user.
     *
     * <p>Was a local two-query lookup (phone, then email) repeated on every
     * call. Now the shared cached lookup, which on most requests returns the
     * principal the JWT filter already built — zero queries.
     */
    private User getCurrentUser() {
        return userLookupService.currentUser();
    }

    /**
     * Rider requests to join a specific active ride.
     * Creates a RideRequest + a PENDING RidePassenger, then notifies the driver.
     *
     * <p>Before accepting the request the service validates that the passenger's
     * pickupâ†’destination vector is directionally compatible with the ride's route
     * (same general direction, pickup within the route corridor). Requests that
     * would require the driver to backtrack or deviate significantly are rejected.
     */
    @Transactional
    public RideResponseDTO requestSharedRide(RideRequestDTO requestDTO) {
        User passenger = getCurrentUser();

        Ride ride = rideRepository.findById(requestDTO.getRideId())
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        // Pooling: allow joining a forming pool AND an in-progress ride, so riders
        // ahead on the corridor can hop into a moving auto that still has seats.
        if (ride.getStatus() != RideStatus.POOL_FORMING
                && ride.getStatus() != RideStatus.STARTED) {
            throw new IllegalStateException("Ride is not accepting passengers");
        }

        if (ride.getRoute() != null && ride.getRoute().getAvailableSeats() <= 0) {
            throw new IllegalStateException("No seats available");
        }

        // Block only if the rider currently has an ACTIVE seat on this ride.
        // A rider who previously LEFT (or was REJECTED) is allowed to rejoin —
        // their existing row is reactivated below (the (ride, passenger) unique
        // constraint means we must reuse it rather than insert a new one).
        var existingPassenger = ridePassengerRepository.findByRideAndPassenger(ride, passenger);
        if (existingPassenger.isPresent()
                && existingPassenger.get().getStatus() != RidePassengerStatus.LEFT
                && existingPassenger.get().getStatus() != RidePassengerStatus.REJECTED) {
            throw new IllegalStateException("You have already requested or joined this ride");
        }

        // Prevent passenger from having multiple active rides simultaneously
        boolean alreadyInActiveRide = ridePassengerRepository
                .findByPassenger(passenger)
                .stream()
                .anyMatch(rp ->
                    (rp.getStatus() == RidePassengerStatus.CONFIRMED ||
                     rp.getStatus() == RidePassengerStatus.PENDING) &&
                    (rp.getRide().getStatus() == RideStatus.POOL_FORMING ||
                     rp.getRide().getStatus() == RideStatus.STARTED));
        if (alreadyInActiveRide) {
            throw new IllegalStateException(
                    "You already have an active ride. Please complete or cancel it before joining another.");
        }

        // â”€â”€ Direction compatibility gate â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
        // Ensure the passenger is travelling in the same general direction as the
        // driver's route. If not, reject immediately so the passenger is not shown
        // (or able to join) a ride heading the opposite way.
        if (ride.getRoute() != null) {
            Route route = ride.getRoute();
            if (route.getOriginLat() != null && route.getDestinationLat() != null) {
                if (!isDirectionCompatible(route,
                        requestDTO.getPickupLat(), requestDTO.getPickupLng(),
                        requestDTO.getDestLat(),   requestDTO.getDestLng())) {
                    throw new IllegalArgumentException(
                            "Your destination is not in the same direction as this ride. " +
                            "Please search for a ride that matches your route.");
                }
                if (!isPickupWithinCorridor(route,
                        requestDTO.getPickupLat(), requestDTO.getPickupLng())) {
                    throw new IllegalArgumentException(
                            "Your pickup location is too far from this ride's route corridor.");
                }
                if (ride.getStatus() == RideStatus.STARTED) {
                    double[] driverCoords = getDriverCurrentCoordinates(ride);
                    if (driverCoords != null) {
                        double tDriver = projectionParameter(
                                driverCoords[0], driverCoords[1],
                                route.getOriginLat(), route.getOriginLng(),
                                route.getDestinationLat(), route.getDestinationLng());
                        double tPickup = projectionParameter(
                                requestDTO.getPickupLat(), requestDTO.getPickupLng(),
                                route.getOriginLat(), route.getOriginLng(),
                                route.getDestinationLat(), route.getDestinationLng());
                        if (tPickup < tDriver - 0.01) {
                            throw new IllegalStateException("The driver has already passed your pickup location.");
                        }
                    }
                }
            }
        }
        // â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

        Point pickup = geometryFactory.createPoint(
                new Coordinate(requestDTO.getPickupLng(), requestDTO.getPickupLat()));
        pickup.setSRID(SRID);
        Point destination = geometryFactory.createPoint(
                new Coordinate(requestDTO.getDestLng(), requestDTO.getDestLat()));
        destination.setSRID(SRID);

        RideRequest rideRequest = RideRequest.builder()
                .passenger(passenger)
                .pickupLocation(pickup)
                .destinationLocation(destination)
                .pickupLocationName(requestDTO.getPickupLocation())
                .destinationName(requestDTO.getDestination())
                .pickupTime(parsePickupTime(requestDTO.getPickupTime()))
                .status("REQUESTED")
                .matchedRide(ride)
                .build();
        rideRequestRepository.save(rideRequest);

        // Pending row â€” promoted to CONFIRMED when driver accepts.
        // Reactivate the rider's prior row if they had left, otherwise create one.
        RidePassenger ridePassenger;
        if (existingPassenger.isPresent()) {
            ridePassenger = existingPassenger.get();
            ridePassenger.setPickupLocation(pickup);
            ridePassenger.setDestinationLocation(destination);
            ridePassenger.setStatus(RidePassengerStatus.PENDING);
            ridePassenger.setRideRequest(rideRequest);
            ridePassenger.setFareShare(null);
            ridePassenger.setJoinedAt(null);
        } else {
            ridePassenger = RidePassenger.builder()
                    .ride(ride)
                    .passenger(passenger)
                    .pickupLocation(pickup)
                    .destinationLocation(destination)
                    .status(RidePassengerStatus.PENDING)
                    .rideRequest(rideRequest)
                    .build();
        }
        ridePassengerRepository.save(ridePassenger);

        if (ride.getDriver() != null) {
            NewRiderRequestEvent event = new NewRiderRequestEvent();
            event.rideId = String.valueOf(ride.getId());
            event.requestId = String.valueOf(rideRequest.getId());
            event.riderId = String.valueOf(passenger.getId());
            event.pickupLat = requestDTO.getPickupLat();
            event.pickupLng = requestDTO.getPickupLng();
            event.dropLat = requestDTO.getDestLat();
            event.dropLng = requestDTO.getDestLng();
            notificationService.notifyDriverNewRequest(ride.getDriver().getId(), event);
        }

        return toResponse(ride);
    }

    // -----------------------------------------------------------------------
    // Direction helpers (duplicated here to keep RideService self-contained)
    // -----------------------------------------------------------------------

    /**
     * Returns true when the passenger's travel vector is within
     * {@value MAX_DIRECTION_ANGLE_DEG}Â° of the route's direction vector.
     */
    private boolean isDirectionCompatible(Route route,
                                          double pPickupLat, double pPickupLng,
                                          double pDestLat,   double pDestLng) {
        double midLat = (route.getOriginLat() + route.getDestinationLat()) / 2.0;
        double cosLat = Math.cos(Math.toRadians(midLat));

        double rVecLat = route.getDestinationLat() - route.getOriginLat();
        double rVecLng = (route.getDestinationLng() - route.getOriginLng()) * cosLat;

        double pVecLat = pDestLat - pPickupLat;
        double pVecLng = (pDestLng - pPickupLng) * cosLat;

        double dot  = rVecLat * pVecLat + rVecLng * pVecLng;
        double rMag = Math.sqrt(rVecLat * rVecLat + rVecLng * rVecLng);
        double pMag = Math.sqrt(pVecLat * pVecLat + pVecLng * pVecLng);

        if (rMag < 1e-9 || pMag < 1e-9) return false;

        double cosAngle = Math.max(-1.0, Math.min(1.0, dot / (rMag * pMag)));
        return Math.toDegrees(Math.acos(cosAngle)) <= MAX_DIRECTION_ANGLE_DEG;
    }

    /**
     * Returns true when the passenger's pickup is within
     * {@value MAX_CORRIDOR_DEVIATION_METERS} m of the route's straight-line corridor.
     */
    private boolean isPickupWithinCorridor(Route route, double pLat, double pLng) {
        double aLat = route.getOriginLat(),      aLng = route.getOriginLng();
        double bLat = route.getDestinationLat(), bLng = route.getDestinationLng();
        double cosLat = Math.cos(Math.toRadians((aLat + bLat) / 2.0));

        double ax = aLng * cosLat * METERS_PER_DEGREE, ay = aLat * METERS_PER_DEGREE;
        double bx = bLng * cosLat * METERS_PER_DEGREE, by = bLat * METERS_PER_DEGREE;
        double px = pLng * cosLat * METERS_PER_DEGREE, py = pLat * METERS_PER_DEGREE;

        double abx = bx - ax, aby = by - ay;
        double segLenSq = abx * abx + aby * aby;
        if (segLenSq < 1e-9) {
            double dx = px - ax, dy = py - ay;
            return Math.sqrt(dx * dx + dy * dy) <= MAX_CORRIDOR_DEVIATION_METERS;
        }
        double cross = Math.abs(abx * (ay - py) - aby * (ax - px));
        return (cross / Math.sqrt(segLenSq)) <= MAX_CORRIDOR_DEVIATION_METERS;
    }

    // -----------------------------------------------------------------------
    // Remaining service methods
    // -----------------------------------------------------------------------

    /**
     * Safely parse incoming pickupTime ISO strings (handles UTC "Z", offset "+05:30", or naive ISO).
     */
    private LocalDateTime parsePickupTime(String timeStr) {
        if (timeStr == null || timeStr.isBlank()) {
            return LocalDateTime.now();
        }
        try {
            if (timeStr.endsWith("Z") || timeStr.contains("+")) {
                return java.time.OffsetDateTime.parse(timeStr)
                        .atZoneSameInstant(java.time.ZoneId.of("Asia/Kolkata"))
                        .toLocalDateTime();
            }
            return LocalDateTime.parse(timeStr);
        } catch (Exception e) {
            try {
                return java.time.Instant.parse(timeStr)
                        .atZone(java.time.ZoneId.of("Asia/Kolkata"))
                        .toLocalDateTime();
            } catch (Exception ignored) {
                return LocalDateTime.now();
            }
        }
    }

    /**
     * Returns ALL rides the current passenger has ever been part of (full history).
     * Includes PENDING, CONFIRMED, DROPPED, COMPLETED, LEFT, REJECTED statuses.
     */
    @Transactional(readOnly = true)
    public List<RideResponseDTO> getPassengerSharedRides() {
        User passenger = getCurrentUser();
        List<RidePassenger> passengerRows = ridePassengerRepository.findByPassenger(passenger);
        return passengerRows.stream()
                .filter(rp -> rp.getRide() != null)
                .map(rp -> toResponseForPassenger(rp.getRide(), rp))
                .filter(r -> r.getRideId() != null)
                // deduplicate by rideId (keep the latest row for this ride)
                .collect(java.util.stream.Collectors.toMap(
                        RideResponseDTO::getRideId,
                        r -> r,
                        (a, b) -> b,
                        java.util.LinkedHashMap::new))
                .values()
                .stream()
                .sorted(java.util.Comparator.comparing(
                        r -> r.getRequestedTime() != null ? r.getRequestedTime() : java.time.LocalDateTime.MIN,
                        java.util.Comparator.reverseOrder()))
                .collect(Collectors.toList());
    }

    /**
     * Passenger leaves a pooled ride before it starts.
     * Sets their RidePassenger status to LEFT and restores the seat.
     */
    @Transactional
    public RideResponseDTO leaveSharedRide(Long rideId) {
        User passenger = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        if (ride.getStatus() != RideStatus.POOL_FORMING) {
            throw new IllegalStateException("Cannot leave ride after it has started");
        }

        RidePassenger ridePassenger = ridePassengerRepository
                .findByRideAndPassenger(ride, passenger)
                .orElseThrow(() -> new RuntimeException("You are not part of this ride"));

        // Allow both PENDING (not yet accepted) and CONFIRMED passengers to leave
        if (ridePassenger.getStatus() != RidePassengerStatus.CONFIRMED
                && ridePassenger.getStatus() != RidePassengerStatus.PENDING) {
            throw new IllegalStateException("You are not an active passenger on this ride");
        }

        removePassengerFromPool(ride, ridePassenger);
        return toResponse(ride);
    }

    /**
     * Driver sees rides in POOL_FORMING status.
     */
    @Transactional(readOnly = true)
    public List<RideResponseDTO> getAvailableSharedRides() {
        return rideRepository.findByStatus(RideStatus.POOL_FORMING)
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    /**
     * Returns pending RideRequests for a specific ride (driver view).
     */
    @Transactional(readOnly = true)
    public List<PendingRequestDTO> getPendingRequests(Long rideId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));
        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not the driver of this ride");
        }
        return rideRequestRepository.findByMatchedRideAndStatus(ride, "REQUESTED")
                .stream()
                .map(req -> {
                    User rider = req.getPassenger();
                    String riderName = passengerProfileRepository.findByUser(rider)
                            .map(PassengerProfile::getFullName)
                            .orElse(rider.getPhoneNumber());
                    Double pickupLat = null, pickupLng = null, dropLat = null, dropLng = null;
                    if (req.getPickupLocation() != null) {
                        pickupLat = req.getPickupLocation().getY();
                        pickupLng = req.getPickupLocation().getX();
                    }
                    if (req.getDestinationLocation() != null) {
                        dropLat = req.getDestinationLocation().getY();
                        dropLng = req.getDestinationLocation().getX();
                    }
                    return PendingRequestDTO.builder()
                            .requestId(req.getId())
                            .rideId(rideId)
                            .riderId(rider.getId())
                            .riderName(riderName)
                            .riderPhone(rider.getPhoneNumber())
                            .pickupLat(pickupLat)
                            .pickupLng(pickupLng)
                            .dropLat(dropLat)
                            .dropLng(dropLng)
                            .pickupName(req.getPickupLocationName())
                            .destName(req.getDestinationName())
                            .status(req.getStatus())
                            .build();
                })
                .collect(Collectors.toList());
    }

    /**
     * Driver accepts a passenger's RideRequest â€” promotes their RidePassenger to CONFIRMED.
     */
    @Transactional
    public RideResponseDTO acceptPassengerRequest(Long rideId, Long requestId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not the driver of this ride");
        }
        if (ride.getStatus() == RideStatus.COMPLETED || ride.getStatus() == RideStatus.CANCELLED) {
            throw new IllegalStateException("Cannot accept passengers on a " + ride.getStatus() + " ride");
        }
        driverDuesService.assertCanDrive(driver);

        RideRequest request = rideRequestRepository.findById(requestId)
                .orElseThrow(() -> new RuntimeException("Request not found"));

        if (!request.getMatchedRide().getId().equals(rideId)) {
            throw new IllegalArgumentException("Request does not belong to this ride");
        }

        if (!"REQUESTED".equals(request.getStatus())) {
            throw new IllegalStateException("Request is no longer pending");
        }

        // Lock the Route row to prevent concurrent overbooking.
        // Re-check seat availability under the lock before confirming.
        if (ride.getRoute() != null) {
            Route lockedRoute = routeRepository.findByIdForUpdate(ride.getRoute().getId())
                    .orElseThrow(() -> new RuntimeException("Route not found"));
            if (lockedRoute.getAvailableSeats() <= 0) {
                throw new IllegalStateException("No seats available – ride is full");
            }
            lockedRoute.setAvailableSeats(lockedRoute.getAvailableSeats() - 1);
            routeRepository.save(lockedRoute);
        }

        RidePassenger ridePassenger = ridePassengerRepository
                .findByRideAndPassenger(ride, request.getPassenger())
                .orElseThrow(() -> new RuntimeException("RidePassenger record not found"));

        ridePassenger.setStatus(RidePassengerStatus.CONFIRMED);
        ridePassenger.setJoinedAt(LocalDateTime.now());
        ridePassengerRepository.save(ridePassenger);

        request.setStatus("ACCEPTED");
        rideRequestRepository.save(request);

        PassengerAddedEvent event = new PassengerAddedEvent();
        event.rideId = String.valueOf(rideId);
        event.passengerId = String.valueOf(request.getPassenger().getId());
        event.passengerPhone = request.getPassenger().getPhoneNumber();
        event.passengerEmail = request.getPassenger().getEmail() != null
                ? request.getPassenger().getEmail() : request.getPassenger().getPhoneNumber();
        notificationService.notifyPassengerAccepted(rideId, event);

        // Broadcast updated seat count so riders waiting on RouteMatchScreen see it in real time.
        if (ride.getRoute() != null) {
            Route updatedRoute = routeRepository.findById(ride.getRoute().getId()).orElse(ride.getRoute());
            RouteResponseDTO routeUpdate = RouteResponseDTO.builder()
                    .routeId(updatedRoute.getId())
                    .rideId(rideId)
                    .driverPhone(updatedRoute.getDriver() != null ? updatedRoute.getDriver().getPhoneNumber() : null)
                    .status(updatedRoute.getStatus())
                    .originLat(updatedRoute.getOriginLat())
                    .originLng(updatedRoute.getOriginLng())
                    .destinationLat(updatedRoute.getDestinationLat())
                    .destinationLng(updatedRoute.getDestinationLng())
                    .originAddress(updatedRoute.getOriginAddress())
                    .destinationAddress(updatedRoute.getDestinationAddress())
                    .vehicleType(updatedRoute.getVehicleType() != null
                            ? updatedRoute.getVehicleType().name() : null)
                    .totalSeats(updatedRoute.getTotalSeats())
                    .availableSeats(updatedRoute.getAvailableSeats())
                    .earnings(0.0)
                    .build();
            notificationService.broadcastRouteUpdated(routeUpdate);
        }

        // If the rider joined an already in-progress ride, push RIDE_STARTED so
        // their app transitions straight into the in-progress view (they missed
        // the original broadcast sent at start time). Existing riders re-receiving
        // it is a harmless no-op.
        if (ride.getStatus() == RideStatus.STARTED) {
            notificationService.broadcastRideStarted(rideId);
        }

        // Recalculate dynamic pooled fares for all onboard passengers and broadcast FARE_UPDATED
        recalculateAndBroadcastPoolFares(ride);

        return toResponse(ride);
    }

    /**
     * Driver starts the ride. Drivers may start the route immediately without waiting for riders.
     */
    @Transactional
    public RideResponseDTO startSharedRide(Long rideId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not authorized to start this ride");
        }
        if (ride.getStatus() != RideStatus.POOL_FORMING) {
            throw new IllegalStateException("Ride cannot be started in status " + ride.getStatus());
        }

        // Starting a ride is taking on new work — blocked while dues are unpaid.
        driverDuesService.assertCanDrive(driver);

        ride.setStartTime(LocalDateTime.now());
        ride.setStatus(RideStatus.STARTED);
        rideRepository.save(ride);

        notificationService.broadcastRideStarted(rideId);
        return toResponse(ride);
    }

    /**
     * Driver signals they have arrived at the pickup point (pooled ride).
     */
    @Transactional(readOnly = true)
    public void markDriverArrived(Long rideId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));
        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not authorized for this ride");
        }
        if (ride.getStatus() == RideStatus.COMPLETED || ride.getStatus() == RideStatus.CANCELLED) {
            throw new IllegalStateException("Ride is already " + ride.getStatus());
        }
        notificationService.broadcastDriverArrived(rideId);
    }

    /**
     * Driver completes the ride.
     * Marks all CONFIRMED passengers as COMPLETED.
     */
    @Transactional
    public RideResponseDTO completeSharedRide(Long rideId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("Unauthorized driver");
        }

        // A repeated POST must not re-run the fare loop or re-bill the driver.
        // The settlement's unique key would catch the second charge anyway, but
        // returning early keeps the passenger rows and broadcasts clean too.
        if (ride.getStatus() == RideStatus.COMPLETED) {
            return toResponse(ride);
        }
        if (ride.getStatus() == RideStatus.CANCELLED) {
            throw new IllegalStateException("Cannot complete a cancelled ride");
        }

        ride.setEndTime(LocalDateTime.now());
        ride.setStatus(RideStatus.COMPLETED);
        rideRepository.save(ride);

        List<RidePassenger> confirmed = ridePassengerRepository
                .findByRideAndStatus(ride, RidePassengerStatus.CONFIRMED);
        for (RidePassenger rp : confirmed) {
            rp.setStatus(RidePassengerStatus.COMPLETED);
        }
        ridePassengerRepository.saveAll(confirmed);

        List<RidePassenger> dropped = ridePassengerRepository
                .findByRideAndStatus(ride, RidePassengerStatus.DROPPED);
        List<RidePassenger> travelled = new ArrayList<>(confirmed);
        travelled.addAll(dropped);

        VehicleType vehicle = VehicleType.AUTO;
        if (ride.getRoute() != null && ride.getRoute().getVehicleType() != null) {
            vehicle = ride.getRoute().getVehicleType();
        }
        DynamicPoolFareResult dynamicFares = fareCalculationService.calculateDynamicPoolFares(vehicle, travelled);

        // Only update fares for passengers completing NOW — never retroactively
        // mutate the locked fare of an already-dropped passenger.
        for (RidePassenger rp : confirmed) {
            if (rp.getPassenger() != null) {
                Double share = dynamicFares.getPassengerFares().get(rp.getPassenger().getId());
                if (share != null) rp.setFareShare(share);
            }
        }
        ridePassengerRepository.saveAll(confirmed);

        rideSettlementService.settlePooledRide(ride, travelled);

        DriverProfile driverProfile = driverProfileRepository.findByUser(driver).orElse(null);
        List<RideCompletedEvent> events = new ArrayList<>();
        for (RidePassenger rp : confirmed) {
            RideCompletedEvent event = new RideCompletedEvent();
            event.rideId = String.valueOf(rideId);
            event.passengerPhone = rp.getPassenger().getPhoneNumber();
            event.passengerEmail = rp.getPassenger().getEmail() != null
                    ? rp.getPassenger().getEmail() : rp.getPassenger().getPhoneNumber();
            event.fareAmount = rp.getFareShare() != null ? rp.getFareShare() : 0.0;
            event.distanceKm = dynamicFares.getPassengerDistances().getOrDefault(rp.getPassenger().getId(), 0.0);
            if (rp.getConvenienceFee() != null) {
                event.convenienceFee = rp.getConvenienceFee().doubleValue();
            }
            if (driverProfile != null) {
                event.driverName = driverProfile.getFullName();
                event.driverUpiId = driverProfile.getUpiId();
            }
            events.add(event);
        }

        // â”€â”€ Update route total earnings â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
        if (ride.getRoute() != null) {
            double total = travelled.stream()
                    .mapToDouble(rp -> rp.getFareShare() != null ? rp.getFareShare() : 0.0)
                    .sum();
            Route route = ride.getRoute();
            route.setTotalEarnings(total);
            route.setStatus("COMPLETED");
            route.setEndTime(LocalDateTime.now());
            route.setCompletedAt(LocalDateTime.now());
            routeRepository.save(route);
        }

        notificationService.broadcastRideCompleted(rideId, events);
        return toResponse(ride);
    }

    /**
     * Driver drops a confirmed passenger at their destination mid-route.
     * Frees up the seat so new riders can join. Does NOT auto-complete the ride.
     */
    @Transactional
    public void dropPassenger(Long rideId, Long passengerId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not the driver of this ride");
        }
        if (ride.getStatus() != RideStatus.STARTED) {
            throw new IllegalStateException("Cannot drop off passenger when ride is " + ride.getStatus());
        }

        RidePassenger ridePassenger = ridePassengerRepository.findByRide(ride).stream()
                .filter(rp -> rp.getPassenger().getId().equals(passengerId)).findFirst()
                .orElseThrow(() -> new RuntimeException("Passenger not found on this ride"));

        if (ridePassenger.getStatus() != RidePassengerStatus.CONFIRMED) {
            throw new IllegalStateException("Passenger is not currently on board");
        }

        ridePassenger.setStatus(RidePassengerStatus.DROPPED);
        ridePassengerRepository.save(ridePassenger);

        // Recalculate dynamic pooled fares for all travelled / active passengers
        recalculateAndBroadcastPoolFares(ride);

        Double fare = ridePassenger.getFareShare() != null ? ridePassenger.getFareShare() : 0.0;
        java.math.BigDecimal convenienceFee = platformFeeService
                .convenienceFeeFor(java.math.BigDecimal.valueOf(fare))
                .min(java.math.BigDecimal.valueOf(fare));
        ridePassenger.setConvenienceFee(convenienceFee);
        ridePassengerRepository.save(ridePassenger);

        double distanceKm = 0.0;
        if (ridePassenger.getPickupLocation() != null && ridePassenger.getDestinationLocation() != null) {
            double straightLine = calculateDistance(
                    ridePassenger.getPickupLocation().getY(), ridePassenger.getPickupLocation().getX(),
                    ridePassenger.getDestinationLocation().getY(), ridePassenger.getDestinationLocation().getX());
            distanceKm = Math.round(straightLine * VehicleType.ROAD_FACTOR * 100.0) / 100.0;
        }

        if (ride.getRoute() != null) {
            releaseSeat(ride.getRoute().getId());
        }

        DriverProfile driverProfile = driverProfileRepository.findByUser(driver).orElse(null);
        DropPassengerEvent event = new DropPassengerEvent();
        event.rideId = String.valueOf(rideId);
        event.passengerPhone = ridePassenger.getPassenger().getPhoneNumber();
        event.passengerEmail = ridePassenger.getPassenger().getEmail() != null
                ? ridePassenger.getPassenger().getEmail() : ridePassenger.getPassenger().getPhoneNumber();
        event.fareAmount = fare;
        event.distanceKm = distanceKm;
        event.convenienceFee = convenienceFee.doubleValue();
        if (driverProfile != null) {
            event.driverName = driverProfile.getFullName();
            event.driverUpiId = driverProfile.getUpiId();
        }
        notificationService.notifyPassengerDropped(rideId, event);
    }

    /**
     * Return one seat to a route after a passenger is dropped off or leaves.
     * <p>
     * Takes the same pessimistic write lock the accept path uses so a
     * concurrent accept and release cannot lose an update, and clamps to
     * {@code totalSeats} so a repeated call can never inflate a 3-seat auto
     * into selling a 4th seat.
     */
    private void releaseSeat(Long routeId) {
        Route route = routeRepository.findByIdForUpdate(routeId)
                .orElseThrow(() -> new RuntimeException("Route not found"));
        int capacity = route.getTotalSeats() != null ? route.getTotalSeats() : 0;
        int available = route.getAvailableSeats() != null ? route.getAvailableSeats() : 0;
        route.setAvailableSeats(Math.min(capacity, available + 1));
        routeRepository.save(route);
    }

    /** Vehicle type backing a ride's route, as a wire string. Null when unknown. */
    private String routeVehicleType(Ride ride) {
        if (ride.getRoute() == null || ride.getRoute().getVehicleType() == null) return null;
        return ride.getRoute().getVehicleType().name();
    }

     /** Driver confirms cash payment received from a specific passenger. */
     @Transactional
     public void confirmCashPayment(Long rideId, Long passengerId) {
         User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));
        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not the driver of this ride");
        }
        RidePassenger rp = ridePassengerRepository.findByRide(ride).stream()
                .filter(p -> p.getPassenger().getId().equals(passengerId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Passenger not found on this ride"));
        rp.setCashConfirmed(true);
        ridePassengerRepository.save(rp);
    }

    // Transactional because ride.getDriver() is a lazy @ManyToOne. It resolved
    // through the open-in-view session before; that is now off.
    @Transactional
    public void requestDropOff(Long rideId) {
        User passenger = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        if (ride.getStatus() != RideStatus.STARTED) {
            throw new IllegalStateException("Ride is not in progress");
        }

        ridePassengerRepository.findByRideAndPassenger(ride, passenger)
                .orElseThrow(() -> new RuntimeException("You are not on this ride"));

        // Notify driver to drop this passenger at the next stop
        if (ride.getDriver() != null) {
            NewRiderRequestEvent event = new NewRiderRequestEvent();
            event.type = "DROP_OFF_REQUESTED";
            event.rideId = String.valueOf(rideId);
            event.riderId = String.valueOf(passenger.getId());
            event.passengerPhone = passenger.getPhoneNumber();
            // Re-use the driver request channel with a DROP_OFF_REQUESTED type signal
            // Driver app handles type = "DROP_OFF_REQUESTED"
            notificationService.notifyDriverNewRequest(ride.getDriver().getId(), event);
        }
    }

     /** Rider rates the driver after a ride. */
     @Transactional
     public void rateDriver(Long rideId, int rating) {
         User passenger = getCurrentUser();
         Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        ridePassengerRepository.findByRideAndPassenger(ride, passenger)
                .orElseThrow(() -> new SecurityException("You are not a passenger on this ride"));

        if (ride.getStatus() != RideStatus.COMPLETED) {
            throw new IllegalStateException("Can only rate a completed ride");
        }

        if (ride.getDriver() == null) {
            throw new IllegalStateException("No driver on this ride");
        }

        DriverProfile profile = driverProfileRepository.findByUser(ride.getDriver())
                .orElseThrow(() -> new RuntimeException("Driver profile not found"));

        // Running average (handle null for legacy rows)
        int currentCount = profile.getRatingCount() != null ? profile.getRatingCount() : 0;
        double currentAvg = profile.getAverageRating() != null ? profile.getAverageRating() : 0.0;
        int newCount = currentCount + 1;
        double newAvg = ((currentAvg * currentCount) + rating) / newCount;
        profile.setRatingCount(newCount);
        profile.setAverageRating(newAvg);
        driverProfileRepository.save(profile);
    }

    /**
     * Returns all passengers on a ride (for driver view).
     * Includes PENDING, CONFIRMED, and DROPPED â€” excludes LEFT/REJECTED.
     */
    @Transactional(readOnly = true)
    public List<PassengerInfoDTO> getRidePassengers(Long rideId) {
        User driver = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));
        if (ride.getDriver() == null || !ride.getDriver().getId().equals(driver.getId())) {
            throw new SecurityException("You are not the driver of this ride");
        }

        return ridePassengerRepository.findByRide(ride)
                .stream()
                .filter(rp -> rp.getStatus() != RidePassengerStatus.LEFT
                           && rp.getStatus() != RidePassengerStatus.REJECTED)
                .map(rp -> {
                    String name = passengerProfileRepository
                            .findByUser(rp.getPassenger())
                            .map(PassengerProfile::getFullName)
                            .orElse(rp.getPassenger().getPhoneNumber());
                    Double pickupLat = null, pickupLng = null, dropLat = null, dropLng = null;
                    if (rp.getPickupLocation() != null) {
                        pickupLat = rp.getPickupLocation().getY();
                        pickupLng = rp.getPickupLocation().getX();
                    }
                    if (rp.getDestinationLocation() != null) {
                        dropLat = rp.getDestinationLocation().getY();
                        dropLng = rp.getDestinationLocation().getX();
                    }
                    return new PassengerInfoDTO(
                            rp.getPassenger().getId(),
                            name,
                            rp.getPassenger().getPhoneNumber(),
                            rp.getPassenger().getEmail(),
                            rp.getStatus().name(),
                            rp.getFareShare(),
                            pickupLat, pickupLng,
                            dropLat, dropLng
                    );
                })
                .collect(Collectors.toList());
    }

    private RideResponseDTO toResponse(Ride ride) {
        User currentUser = userLookupService.currentUserOrNull();
        RidePassenger rp = null;
        if (currentUser != null) {
            try {
                rp = ridePassengerRepository.findByRideAndPassenger(ride, currentUser).orElse(null);
            } catch (Exception ignored) {}
        }
        return toResponseForPassenger(ride, rp);
    }

    private RideResponseDTO toResponseForPassenger(Ride ride, RidePassenger currentRp) {
        List<String> passengerPhones = ridePassengerRepository
                .findByRideAndStatus(ride, RidePassengerStatus.CONFIRMED)
                .stream()
                .map(rp -> rp.getPassenger() != null ? rp.getPassenger().getPhoneNumber() : null)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toList());

        // Pickup / destination: prefer ride fields, fall back to route addresses
        String pickup = ride.getPickupLocation();
        String dest = ride.getDestination();
        if ((pickup == null || pickup.isBlank()) && ride.getRoute() != null) {
            pickup = ride.getRoute().getOriginAddress();
        }
        if ((dest == null || dest.isBlank()) && ride.getRoute() != null) {
            dest = ride.getRoute().getDestinationAddress();
        }

        String passengerStatus = null;
        Double fareShare = null;
        String passengerPickup = null;
        String passengerDest = null;
        LocalDateTime riderRequestedTime = null;

        if (currentRp != null) {
            passengerStatus = currentRp.getStatus() != null ? currentRp.getStatus().name() : null;
            fareShare = currentRp.getFareShare();
            if (currentRp.getRideRequest() != null) {
                passengerPickup = currentRp.getRideRequest().getPickupLocationName();
                passengerDest   = currentRp.getRideRequest().getDestinationName();
                riderRequestedTime = currentRp.getRideRequest().getPickupTime();
            }
            if (riderRequestedTime == null) {
                riderRequestedTime = currentRp.getJoinedAt();
            }
        }

        // Rider sees their own booking/requested time if available; fall back to ride requestedTime / startTime
        LocalDateTime effectiveTime = riderRequestedTime;
        if (effectiveTime == null) {
            effectiveTime = ride.getRequestedTime();
        }
        if (effectiveTime == null) {
            effectiveTime = ride.getStartTime();
        }
        if (effectiveTime == null && ride.getRoute() != null) {
            effectiveTime = ride.getRoute().getStartTime() != null
                    ? ride.getRoute().getStartTime()
                    : ride.getRoute().getCreatedAt();
        }

        DriverProfile driverProfile = ride.getDriver() != null
                ? driverProfileRepository.findByUser(ride.getDriver()).orElse(null)
                : null;

        return RideResponseDTO.builder()
                .rideId(ride.getId())
                .driverEmail(ride.getDriver() != null ? ride.getDriver().getEmail() : null)
                .driverPhone(ride.getDriver() != null ? ride.getDriver().getPhoneNumber() : null)
                .driverName(driverProfile != null ? driverProfile.getFullName() : null)
                .driverUpiId(driverProfile != null ? driverProfile.getUpiId() : null)
                .vehicleNumber(driverProfile != null ? driverProfile.getVehicleRegistration() : null)
                .driverRating(driverProfile != null ? driverProfile.getAverageRating() : null)
                .pickupLocation(pickup)
                .destination(dest)
                .passengerPickup(passengerPickup)
                .passengerDest(passengerDest)
                .requestedTime(effectiveTime)
                .status(ride.getStatus())
                .passengerStatus(passengerStatus)
                .fareShare(fareShare)
                .passengers(passengerPhones)
                .build();
    }

    /**
     * Passenger cancels their own participation in a POOL_FORMING ride.
     * If the ride was already STARTED the passenger should use requestDropOff instead.
     * If no confirmed passengers remain after leaving, the ride is auto-cancelled.
     */
    @Transactional
    public RideResponseDTO cancelRideParticipation(Long rideId) {
        User passenger = getCurrentUser();
        Ride ride = rideRepository.findById(rideId)
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        // Allow cancel for POOL_FORMING (leave) or stale STARTED rides
        if (ride.getStatus() == RideStatus.COMPLETED || ride.getStatus() == RideStatus.CANCELLED) {
            throw new IllegalStateException("Ride is already " + ride.getStatus().name().toLowerCase());
        }

        RidePassenger ridePassenger = ridePassengerRepository
                .findByRideAndPassenger(ride, passenger)
                .orElseThrow(() -> new RuntimeException("You are not part of this ride"));

        if (ridePassenger.getStatus() == RidePassengerStatus.LEFT
                || ridePassenger.getStatus() == RidePassengerStatus.REJECTED
                || ridePassenger.getStatus() == RidePassengerStatus.DROPPED
                || ridePassenger.getStatus() == RidePassengerStatus.COMPLETED) {
            throw new IllegalStateException("Ride participation cannot be cancelled in status "
                    + ridePassenger.getStatus());
        }

        removePassengerFromPool(ride, ridePassenger);
        return toResponse(ride);
    }

    /**
     * Removes a single passenger from a still-forming pool: marks them LEFT,
     * cancels their originating RideRequest (so it stops appearing in the
     * driver's pending-requests list), and frees their seat back to the route.
     *
     * <p>The shared {@link Ride}/{@link Route} is the driver's and is left in
     * {@code POOL_FORMING} regardless of how many passengers remain — one rider
     * leaving must never cancel the route. Only the driver cancels a route
     * (via {@code RouteService.cancelRoute}). The driver's UI is refreshed with
     * a PASSENGER_DROPPED broadcast so the freed seat shows immediately.
     */
    private void removePassengerFromPool(Ride ride, RidePassenger ridePassenger) {
        User rider = ridePassenger.getPassenger();
        ridePassenger.setStatus(RidePassengerStatus.LEFT);
        ridePassengerRepository.save(ridePassenger);

        // Cancel the originating join-request so it stops showing in the driver's
        // pending list and can no longer be accepted.
        RideRequest request = ridePassenger.getRideRequest();
        if (request != null) {
            request.setStatus("CANCELLED");
            rideRequestRepository.save(request);
        }

        if (ride.getRoute() != null) {
            releaseSeat(ride.getRoute().getId());
        }

        // Recalculate dynamic pooled fares for remaining passengers if any
        recalculateAndBroadcastPoolFares(ride);

        // Defer all broadcasts until the transaction COMMITS. Otherwise the driver
        // reacts to PASSENGER_LEFT and re-fetches the passenger list before this
        // LEFT status is committed, reading the stale PENDING/CONFIRMED row — which
        // is exactly why a cancelled rider lingered as "Pending" on the driver.
        final Long rideId = ride.getId();
        final Long driverId = ride.getDriver() != null ? ride.getDriver().getId() : null;
        final String requestId = request != null ? String.valueOf(request.getId()) : null;
        final String riderId = String.valueOf(rider.getId());
        final String riderPhone = rider.getPhoneNumber();
        final RouteResponseDTO routeUpdate = ride.getRoute() != null
                ? buildRouteUpdate(ride.getRoute(), rideId) : null;

        runAfterCommit(() -> {
            // Remove the rider's incoming-request banner so the driver can no
            // longer accept someone who already left.
            if (driverId != null) {
                NewRiderRequestEvent cancelEvent = new NewRiderRequestEvent();
                cancelEvent.type = "REQUEST_CANCELLED";
                cancelEvent.rideId = String.valueOf(rideId);
                cancelEvent.requestId = requestId;
                cancelEvent.riderId = riderId;
                cancelEvent.passengerPhone = riderPhone;
                notificationService.notifyDriverNewRequest(driverId, cancelEvent);
            }

            // Refresh the driver's passenger list (freed seat) without tearing down
            // the ride. This is a LEAVE, not a drop-off — riders must not see
            // fare/rating, so PASSENGER_LEFT (which rider clients ignore) is used.
            PassengerLeftEvent leftEvent = new PassengerLeftEvent();
            leftEvent.rideId = String.valueOf(rideId);
            leftEvent.passengerPhone = riderPhone;
            notificationService.notifyPassengerLeft(rideId, leftEvent);

            // Broadcast the freed seat so other riders' match screens stay accurate.
            if (routeUpdate != null) {
                notificationService.broadcastRouteUpdated(routeUpdate);
            }
        });
    }

    /**
     * Looks up the driver's latest coordinates [lat, lng], checking Redis Geo first then PostgreSQL fallback.
     */
    private double[] getDriverCurrentCoordinates(Ride ride) {
        if (ride == null || ride.getDriver() == null) return null;
        Long driverId = ride.getDriver().getId();
        if (driverLocationGeoRepository != null) {
            org.springframework.data.geo.Point pt = driverLocationGeoRepository.getDriverPosition(driverId);
            if (pt != null) {
                return new double[]{pt.getY(), pt.getX()}; // [lat, lng]
            }
        }
        return driverLocationRepository.findByDriverId(driverId)
                .filter(dl -> dl.getCurrentLocation() != null)
                .map(dl -> new double[]{dl.getCurrentLocation().getY(), dl.getCurrentLocation().getX()})
                .orElse(null);
    }

    /**
     * Returns the scalar projection parameter t of point P onto segment AB.
     */
    private double projectionParameter(
            double pLat, double pLng,
            double aLat, double aLng,
            double bLat, double bLng) {

        double cosLat = Math.cos(Math.toRadians((aLat + bLat) / 2.0));

        double ax = aLng * cosLat;
        double ay = aLat;
        double bx = bLng * cosLat;
        double by = bLat;
        double px = pLng * cosLat;
        double py = pLat;

        double abx = bx - ax;
        double aby = by - ay;
        double apx = px - ax;
        double apy = py - ay;

        double segLenSq = abx * abx + aby * aby;
        if (segLenSq < 1e-9) return 0.0;

        return (apx * abx + apy * aby) / segLenSq;
    }

    private double calculateDistance(double lat1, double lon1, double lat2, double lon2) {
        final double earthRadiusKm = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return earthRadiusKm * c;
    }

    /**
     * Recalculates dynamic fares for all active (CONFIRMED and DROPPED) passengers on this ride,
     * persists their updated fareShare, and broadcasts FARE_UPDATED to riders.
     */
    private void recalculateAndBroadcastPoolFares(Ride ride) {
        if (ride == null) return;
        List<RidePassenger> active = ridePassengerRepository.findByRideAndStatusIn(
                ride, List.of(RidePassengerStatus.CONFIRMED, RidePassengerStatus.DROPPED));
        if (active.isEmpty()) return;

        VehicleType vehicle = VehicleType.AUTO;
        if (ride.getRoute() != null && ride.getRoute().getVehicleType() != null) {
            vehicle = ride.getRoute().getVehicleType();
        }

        DynamicPoolFareResult result = fareCalculationService.calculateDynamicPoolFares(vehicle, active);
        for (RidePassenger rp : active) {
            if (rp.getPassenger() != null) {
                Double share = result.getPassengerFares().get(rp.getPassenger().getId());
                if (share != null) {
                    rp.setFareShare(share);
                }
            }
        }
        ridePassengerRepository.saveAll(active);

        final Long rideId = ride.getId();
        final int activeCount = active.size();
        runAfterCommit(() -> {
            for (RidePassenger rp : active) {
                if (rp.getPassenger() == null) continue;
                FareUpdateEvent event = FareUpdateEvent.builder()
                        .type("FARE_UPDATED")
                        .rideId(String.valueOf(rideId))
                        .passengerPhone(rp.getPassenger().getPhoneNumber())
                        .passengerEmail(rp.getPassenger().getEmail() != null
                                ? rp.getPassenger().getEmail() : rp.getPassenger().getPhoneNumber())
                        .fareAmount(rp.getFareShare())
                        .distanceKm(result.getPassengerDistances().getOrDefault(rp.getPassenger().getId(), 0.0))
                        .totalPoolFare(result.getTotalPoolFare())
                        .activePassengers(activeCount)
                        .build();
                notificationService.broadcastFareUpdate(rideId, event);
            }
        });
    }

    /** Builds a seat-count snapshot DTO for ROUTE_UPDATED broadcasts. */
    private RouteResponseDTO buildRouteUpdate(Route route, Long rideId) {
        return RouteResponseDTO.builder()
                .routeId(route.getId())
                .rideId(rideId)
                .driverPhone(route.getDriver() != null ? route.getDriver().getPhoneNumber() : null)
                .status(route.getStatus())
                .originLat(route.getOriginLat())
                .originLng(route.getOriginLng())
                .destinationLat(route.getDestinationLat())
                .destinationLng(route.getDestinationLng())
                .originAddress(route.getOriginAddress())
                .destinationAddress(route.getDestinationAddress())
                .vehicleType(route.getVehicleType() != null ? route.getVehicleType().name() : null)
                .totalSeats(route.getTotalSeats())
                .availableSeats(route.getAvailableSeats())
                .earnings(0.0)
                .build();
    }

    /** Runs {@code action} after the current transaction commits (or immediately
     *  if no transaction is active), so WebSocket consumers read committed state. */
    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}


