package com.backend.iniato.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Builder;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@Builder
public class RouteResponseDTO {
    private Long routeId;
    private Long rideId;
    private String driverPhone;
    private String status;
    private String rideStatus;
    private Double originLat;
    private Double originLng;
    private Double destinationLat;
    private Double destinationLng;
    private String originAddress;       // human-readable start name
    private String destinationAddress;  // human-readable end name
    /** BIKE, AUTO or CAB — see {@link com.backend.iniato.enums.VehicleType}. */
    private String vehicleType;
    private Integer totalSeats;
    private Integer availableSeats;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime startTime;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime createdAt;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime completedAt;

    private Double earnings;
}
