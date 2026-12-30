package com.backend.iniato.services;

import com.backend.iniato.dto.PaymentRequestDTO;
import com.backend.iniato.dto.PaymentResponseDTO;
import com.backend.iniato.entity.Payment;
import com.backend.iniato.entity.Ride;
import com.backend.iniato.entity.RidePassenger;
import com.backend.iniato.enums.RidePassengerStatus;
import com.backend.iniato.repo.PaymentRepository;
import com.backend.iniato.repo.RideRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final RideRepository rideRepository;

    /**
     * Split fare equally among passengers for a completed shared ride
     */
    // Transactional because ride.getPassengers() is a lazy @OneToMany. This
    // used to work only by accident, via the open-in-view session; that is now
    // off (it silently turns one query into several per response), so the
    // boundary has to be declared.
    @org.springframework.transaction.annotation.Transactional
    public PaymentResponseDTO splitSharedFare(PaymentRequestDTO request) {
        Ride ride = rideRepository.findById(request.getRideId())
                .orElseThrow(() -> new RuntimeException("Ride not found"));

        List<RidePassenger> completed = ride.getPassengers().stream()
                .filter(rp -> rp.getStatus() == RidePassengerStatus.COMPLETED)
                .toList();

        int passengerCount = completed.size();
        if (passengerCount == 0) {
            throw new IllegalStateException(
                    "Cannot split fare: no completed passengers on this ride");
        }
        if (request.getAmount() <= 0) {
            throw new IllegalArgumentException("Payment amount must be positive");
        }
        double splitAmount = request.getAmount() / passengerCount;

        for (RidePassenger rp : completed) {
            Payment payment = Payment.builder()
                    .ride(ride)
                    .passenger(rp.getPassenger())
                    .amount(splitAmount)
                    .paymentMethod(request.getPaymentMethod())
                    .status("SUCCESS")
                    .timestamp(LocalDateTime.now())
                    .build();

            paymentRepository.save(payment);
        }

        return new PaymentResponseDTO("SUCCESS",
                "Fare split among " + passengerCount + " passengers",
                request.getAmount());
    }
}
