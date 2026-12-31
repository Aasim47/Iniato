package com.backend.iniato.dto;

import lombok.Data;

@Data
public class DriverProfileRequest {
    private String fullName;
    private String phoneNumber;
    private String vehicleRegistration;
    private String licenseNumber;
    /** AUTO, BIKE, CAB */
    private String vehicleType;
    /** Optional UPI ID (e.g. ramesh@okaxis) for post-ride QR payments. */
    private String upiId;
}