package com.tenderflow.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Soli campi che il client può impostare alla creazione di una gara. */
public record CreateTenderRequest(
        String title,
        String description,
        BigDecimal budget,
        LocalDate closingDate,
        String status
) {}
