package com.backend.iniato.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DynamicPoolFareResult {
    private double totalPoolFare;
    private Map<Long, Double> passengerFares;       // passengerId -> fareShare
    private Map<Long, Double> passengerDistances;   // passengerId -> distanceKm
}

