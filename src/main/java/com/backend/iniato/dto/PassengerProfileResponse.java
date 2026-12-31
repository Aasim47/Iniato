package com.backend.iniato.dto;


import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PassengerProfileResponse {
    private String email;
    private String fullName;
    private String phoneNumber;
    private String gender;
    private String autoRegistrationNumber;
    private String licenseNumber;
    private boolean onlineStatus;
}