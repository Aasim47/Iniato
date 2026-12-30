package com.backend.iniato.controller;

import com.backend.iniato.dto.DriverLocationBroadcastDTO;
import com.backend.iniato.dto.DriverLocationUpdateDTO;
import com.backend.iniato.dto.PassengerLocationBroadcastDTO;
import com.backend.iniato.dto.PassengerLocationUpdateDTO;
import com.backend.iniato.entity.User;
import com.backend.iniato.services.DriverLocationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;

import java.security.Principal;
import java.time.LocalDateTime;

@Controller
public class DriverLocationWebSocketController {

    private final DriverLocationService driverLocationService;
    private final SimpMessagingTemplate messagingTemplate;

    @Autowired
    public DriverLocationWebSocketController(DriverLocationService driverLocationService,
                                             SimpMessagingTemplate messagingTemplate) {
        this.driverLocationService = driverLocationService;
        this.messagingTemplate = messagingTemplate;
    }

    /**
     * Pooled ride: driver sends live GPS location.
     * Authenticated principal overrides payload driverId to prevent spoofing.
     */
    @MessageMapping("/driver/updateLocation")
    public void receiveDriverLocation(DriverLocationUpdateDTO dto, Principal principal) {
        if (dto == null) return;
        Long authUserId = extractUserId(principal);
        if (authUserId != null) {
            dto.setDriverId(authUserId);
        }
        driverLocationService.updateDriverLocation(dto);
    }

    /**
     * Pooled ride: rider sends live GPS location.
     * Re-broadcast to /topic/ride/{rideId}/passenger-location so the driver
     * can see where each waiting rider is on the map.
     */
    @MessageMapping("/rider/updateLocation")
    public void receivePassengerLocation(PassengerLocationUpdateDTO dto, Principal principal) {
        if (dto == null || dto.getRideId() == null) return;
        if (dto.getLatitude() == null || dto.getLongitude() == null) return;
        Long passengerId = extractUserId(principal);
        if (passengerId == null) {
            passengerId = dto.getPassengerId();
        }
        if (passengerId == null) return;
        messagingTemplate.convertAndSend(
                "/topic/ride/" + dto.getRideId() + "/passenger-location",
                new PassengerLocationBroadcastDTO(
                        passengerId,
                        dto.getLatitude(),
                        dto.getLongitude()
                )
        );
    }

    /**
     * Direct ride: driver sends live GPS location.
     * Re-broadcast to /topic/direct-rides/{rideId}/location for the rider map.
     */
    @MessageMapping("/direct-ride/driver/updateLocation")
    public void receiveDirectRideDriverLocation(DriverLocationUpdateDTO dto, Principal principal) {
        if (dto == null || dto.getRideId() == null) return;
        Long driverId = extractUserId(principal);
        if (driverId == null) {
            driverId = dto.getDriverId();
        }
        if (driverId == null) return;
        messagingTemplate.convertAndSend(
                "/topic/direct-rides/" + dto.getRideId() + "/location",
                new DriverLocationBroadcastDTO(
                        driverId,
                        dto.getLatitude(),
                        dto.getLongitude(),
                        LocalDateTime.now().toString()
                )
        );
    }

    /**
     * Direct ride: rider sends live GPS location.
     * Re-broadcast to /topic/direct-rides/{rideId}/passenger-location for the driver map.
     */
    @MessageMapping("/direct-ride/rider/updateLocation")
    public void receiveDirectRidePassengerLocation(PassengerLocationUpdateDTO dto, Principal principal) {
        if (dto == null || dto.getRideId() == null) return;
        if (dto.getLatitude() == null || dto.getLongitude() == null) return;
        Long passengerId = extractUserId(principal);
        if (passengerId == null) {
            passengerId = dto.getPassengerId();
        }
        if (passengerId == null) return;
        messagingTemplate.convertAndSend(
                "/topic/direct-rides/" + dto.getRideId() + "/passenger-location",
                new PassengerLocationBroadcastDTO(
                        passengerId,
                        dto.getLatitude(),
                        dto.getLongitude()
                )
        );
    }

    private Long extractUserId(Principal principal) {
        if (principal instanceof Authentication auth && auth.getPrincipal() instanceof User user) {
            return user.getId();
        }
        return null;
    }
}
