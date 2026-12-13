package com.backend.iniato.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FareUpdateEvent {
    @Builder.Default
    public String type = "FARE_UPDATED";
    public String rideId;
    public String passengerPhone;
    public String passengerEmail;
    public Double fareAmount;
    public Double distanceKm;
    public Double totalPoolFare;
    public Integer activePassengers;
}

