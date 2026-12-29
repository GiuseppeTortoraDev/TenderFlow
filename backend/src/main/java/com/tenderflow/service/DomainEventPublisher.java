package com.tenderflow.service;

import com.tenderflow.model.Bid;
import com.tenderflow.model.Tender;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import org.eclipse.microprofile.reactive.messaging.Channel;
import org.eclipse.microprofile.reactive.messaging.Emitter;
import org.jboss.logging.Logger;

import java.util.concurrent.CompletionStage;

/**
 * Invia a Kafka gli eventi di dominio solo dopo il commit sul database.
 * Se la transazione fallisce, l'evento non parte.
 */
@ApplicationScoped
public class DomainEventPublisher {

    private static final Logger LOG = Logger.getLogger(DomainEventPublisher.class);

    public record BidSaved(Bid bid) {}

    public record TenderChanged(Tender tender) {}

    @Channel("bid-events-out")
    Emitter<Bid> bidEmitter;

    @Channel("tender-events-out")
    Emitter<Tender> tenderEmitter;

    void onBidSaved(@Observes(during = TransactionPhase.AFTER_SUCCESS) BidSaved event) {
        logFailure(bidEmitter.send(event.bid()), "offerta", event.bid().id);
    }

    void onTenderChanged(@Observes(during = TransactionPhase.AFTER_SUCCESS) TenderChanged event) {
        logFailure(tenderEmitter.send(event.tender()), "gara", event.tender().id);
    }

    // I dati sono gia' salvati: un errore di Kafka si registra, ma non annulla l'operazione
    private void logFailure(CompletionStage<Void> sending, String type, Long id) {
        sending.whenComplete((ok, error) -> {
            if (error != null) {
                LOG.errorf(error, "Evento Kafka non inviato (%s #%d)", type, id);
            }
        });
    }
}
