package com.example.mingagent.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record ReadingRequest(
        @NotBlank @Pattern(regexp = "solar|lunar") String dateType,
        @NotBlank String birthDate,
        @Min(0) @Max(12) int hourIndex,
        @NotBlank @Pattern(regexp = "男|女") String gender,
        boolean leapMonth,
        String birthPlace,
        String palmDescription
) {
}
