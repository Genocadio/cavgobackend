package com.nexxserve.cavgomqt.dto.canonical;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Data payload for {@code vehicle.location.observed.v1}. Units are explicit. */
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

    public VehicleLocationObservedData() {
    }

    public VehicleLocationObservedData(String carId, Double latitude, Double longitude,
            Double speedMps, Double accuracyM, Double bearingDeg) {
        this.carId = carId;
        this.latitude = latitude;
        this.longitude = longitude;
        this.speedMps = speedMps;
        this.accuracyM = accuracyM;
        this.bearingDeg = bearingDeg;
    }

    public String getCarId() {
        return carId;
    }

    public Double getLatitude() {
        return latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public Double getSpeedMps() {
        return speedMps;
    }

    public Double getAccuracyM() {
        return accuracyM;
    }

    public Double getBearingDeg() {
        return bearingDeg;
    }
}
