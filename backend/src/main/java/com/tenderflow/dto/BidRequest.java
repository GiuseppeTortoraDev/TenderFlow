package com.tenderflow.dto;

import java.math.BigDecimal;

/** Il fornitore invia solo l'importo: identità e gara derivano da token e URL. */
public record BidRequest(BigDecimal amount) {}
