package com.nexxserve.cavgomain.dto.message;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Data payload of {@code vehicle.location.observed.v1}. Units are explicit. */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class VehicleLocationObservedData {

    @JsonProperty("car_id")
    private String carId;

    private Double latitude;

    private Double longitude;

    @JsonProperty("speed_mps")
    private Double speedMps;

    @JsonProperty("accuracy_m")
    private Double accuracyM;

    @JsonProperty("bearing_deg")
    private Double bearingDeg;
}
