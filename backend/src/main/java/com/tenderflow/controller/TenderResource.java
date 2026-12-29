package com.tenderflow.controller;

import com.tenderflow.dto.CreateTenderRequest;
import com.tenderflow.dto.TenderStatsDTO;
import com.tenderflow.exception.BusinessException;
import com.tenderflow.model.AuditLog;
import com.tenderflow.model.Bid;
import com.tenderflow.model.Tender;
import com.tenderflow.service.DocumentStorageService;
import com.tenderflow.service.DomainEventPublisher.TenderChanged;
import com.tenderflow.service.TenderLifecycleService;
import io.quarkus.panache.common.Page;
import io.quarkus.panache.common.Parameters;
import io.quarkus.panache.common.Sort;
import io.quarkus.security.Authenticated;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SecuritySchemeType;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponses;
import org.eclipse.microprofile.openapi.annotations.security.SecurityRequirement;
import org.eclipse.microprofile.openapi.annotations.security.SecurityScheme;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Path("/api/tenders")
@ApplicationScoped
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Tender Management", description = "Operazioni di gestione, ricerca e aggiudicazione delle gare d'appalto")
@SecurityScheme(securitySchemeName = "jwtAuth", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
public class TenderResource {

    @Inject
    JsonWebToken jwt;
    @Inject
    TenderLifecycleService lifecycleService;
    @Inject
    DocumentStorageService documentStorageService;

    @Inject
    Event<TenderChanged> tenderEvents;

    @GET
    @Authenticated
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Lista gare con filtri, paginazione e ordinamento", description = "Mostra le gare pubbliche e le bozze (DRAFT) del solo buyer creatore.")
    public List<Tender> getTenders(
            @Parameter(description = "Stato della gara (es. DRAFT, OPEN, CLOSED)") @QueryParam("status") String status,
            @Parameter(description = "Budget minimo") @QueryParam("minBudget") BigDecimal minBudget,
            @Parameter(description = "Budget massimo") @QueryParam("maxBudget") BigDecimal maxBudget,
            @Parameter(description = "Parola chiave nel titolo") @QueryParam("title") String title,
            @Parameter(description = "Numero di pagina (0-indexed)") @QueryParam("page") @DefaultValue("0") int page,
            @Parameter(description = "Elementi per pagina") @QueryParam("size") @DefaultValue("10") int size,
            @Parameter(description = "Campo per l'ordinamento (es. id, budget, title, closingDate)") @QueryParam("sortBy") @DefaultValue("id") String sortBy,
            @Parameter(description = "Direzione dell'ordinamento (asc o desc)") @QueryParam("sortOrder") @DefaultValue("asc") String sortOrder) {

        String currentUserEmail = jwt != null ? jwt.getName() : null;

        StringBuilder query = new StringBuilder("1=1");
        Parameters params = new Parameters();

        if (currentUserEmail != null && !currentUserEmail.isBlank()) {
            query.append(" and (status <> 'DRAFT' or createdByEmail = :currentUserEmail)");
            params.and("currentUserEmail", currentUserEmail);
        } else {
            query.append(" and status <> 'DRAFT'");
        }

        if (status != null && !status.isBlank()) {
            query.append(" and status = :status");
            params.and("status", status.toUpperCase());
        }
        if (minBudget != null) {
            query.append(" and budget >= :minBudget");
            params.and("minBudget", minBudget);
        }
        if (maxBudget != null) {
            query.append(" and budget <= :maxBudget");
            params.and("maxBudget", maxBudget);
        }
        if (title != null && !title.isBlank()) {
            query.append(" and lower(title) like :title");
            params.and("title", "%" + title.toLowerCase() + "%");
        }

        Sort sort = "desc".equalsIgnoreCase(sortOrder) ? Sort.by(sortBy).descending() : Sort.by(sortBy).ascending();

        return Tender.find(query.toString(), sort, params)
                .page(Page.of(page, size))
                .list();
    }

    @POST
    @RolesAllowed("BUYER")
    @Transactional
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Crea una nuova gara (Solo BUYER)", description = "Richiede ruolo BUYER.")
    @APIResponses({
            @APIResponse(responseCode = "201", description = "Gara creata con successo"),
            @APIResponse(responseCode = "401", description = "Non autenticato"),
            @APIResponse(responseCode = "403", description = "Ruolo insufficiente (richiesto BUYER)")
    })
    public Response create(CreateTenderRequest request) {
        if (request == null) {
            throw new BusinessException("Dati della gara mancanti");
        }

        String normalizedStatus = (request.status() == null || request.status().isBlank())
                ? "OPEN"
                : request.status().toUpperCase();

        if (!normalizedStatus.equals("DRAFT") && !normalizedStatus.equals("OPEN")) {
            throw new BusinessException("Stato iniziale non valido. Usa DRAFT o OPEN");
        }

        String creatorEmail = jwt.getName();
        String creatorName = jwt.getClaim("fullName");

        Tender tender = new Tender();
        tender.title = request.title();
        tender.description = request.description();
        tender.budget = request.budget();
        tender.closingDate = request.closingDate();
        tender.status = normalizedStatus;
        tender.createdByEmail = creatorEmail;
        tender.createdByName = (creatorName != null && !creatorName.isBlank()) ? creatorName : creatorEmail;
        tender.persist();

        AuditLog.record(tender.id, "CREATED", creatorEmail, tender.createdByName,
                String.format("Gara creata in stato %s con budget € %s", tender.status, tender.budget));

        if ("OPEN".equals(tender.status)) {
            tenderEvents.fire(new TenderChanged(tender));
        }

        return Response.status(Response.Status.CREATED).entity(tender).build();
    }

    @PUT
    @Path("/{id}/publish")
    @RolesAllowed("BUYER")
    @Transactional
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Pubblica una gara in bozza (Solo BUYER creatore)", description = "Passa lo stato da DRAFT a OPEN.")
    public Response publishTender(@Parameter(description = "ID della gara") @PathParam("id") Long id) {
        Tender tender = Tender.findById(id);
        if (tender == null) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }

        verifyOwnership(tender);

        if (!"DRAFT".equalsIgnoreCase(tender.status)) {
            throw new BusinessException("Solo le gare in stato DRAFT possono essere pubblicate");
        }

        tender.status = "OPEN";
        AuditLog.record(tender.id, "PUBLISHED", jwt.getName(), jwt.getClaim("fullName"),
                "Gara pubblicata e aperta alle offerte");
        tenderEvents.fire(new TenderChanged(tender));

        return Response.ok(tender).build();
    }

    @PUT
    @Path("/{id}/close")
    @RolesAllowed("BUYER")
    @Transactional
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Chiudi gara ed aggiudica (Solo BUYER creatore)", description = "Richiede ruolo BUYER e ownership della gara.")
    @APIResponses({
            @APIResponse(responseCode = "200", description = "Gara chiusa ed aggiudicata"),
            @APIResponse(responseCode = "401", description = "Non autenticato"),
            @APIResponse(responseCode = "403", description = "Non sei il proprietario della gara"),
            @APIResponse(responseCode = "404", description = "Gara non trovata")
    })
    public Response closeTender(@Parameter(description = "ID della gara") @PathParam("id") Long id) {
        Tender tender = Tender.findById(id);
        if (tender == null) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }

        verifyOwnership(tender);

        if ("DRAFT".equalsIgnoreCase(tender.status)) {
            throw new BusinessException("Impossibile chiudere una gara ancora in bozza (DRAFT)");
        }

        if ("CLOSED".equalsIgnoreCase(tender.status)) {
            throw new BusinessException("La gara e' gia' stata chiusa");
        }

        Bid winningBid = lifecycleService.closeAndAwardTender(tender, jwt.getName(), jwt.getClaim("fullName"), false);

        if (winningBid == null) {
            return Response.ok()
                    .entity("{\"message\": \"Gara chiusa. Nessuna offerta pervenuta.\", \"tenderId\": " + id + "}")
                    .build();
        }

        return Response.ok(new TenderAwardResult(tender, winningBid)).build();
    }

    private void verifyOwnership(Tender tender) {
        String currentUserEmail = jwt.getName();
        if (tender.createdByEmail != null && !tender.createdByEmail.equalsIgnoreCase(currentUserEmail)) {
            throw new BusinessException("Operazione non consentita: non sei il proprietario di questa gara", Response.Status.FORBIDDEN);
        }
    }

    public record TenderAwardResult(Tender tender, Bid winningBid) {}

    @POST
    @Path("/{id}/document")
    @RolesAllowed("BUYER")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Produces(MediaType.APPLICATION_JSON)
    @Transactional
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Carica capitolato tecnico PDF (Solo BUYER creatore)", description = "Allega o sostituisce un documento PDF (max 10 MB) alla gara.")
    public Response uploadDocument(
            @Parameter(description = "ID della gara") @PathParam("id") Long id,
            @RestForm("file") FileUpload file) {

        Tender tender = Tender.findById(id);
        if (tender == null) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }

        verifyOwnership(tender);

        if (file == null || file.uploadedFile() == null) {
            throw new BusinessException("Seleziona un file PDF da caricare");
        }

        try (InputStream is = Files.newInputStream(file.uploadedFile())) {
            String previousStoredName = tender.documentStoredName;
            String newStoredName = documentStorageService.storePdf(id, file.fileName(), is);

            tender.documentOriginalName = file.fileName();
            tender.documentStoredName = newStoredName;

            if (previousStoredName != null) {
                documentStorageService.deleteQuietly(previousStoredName);
            }

            AuditLog.record(tender.id, "DOCUMENT_UPLOADED", jwt.getName(), jwt.getClaim("fullName"),
                    "Capitolato PDF caricato: " + file.fileName());

            return Response.ok(tender).build();
        } catch (IOException e) {
            throw new BusinessException("Impossibile leggere il file caricato", Response.Status.INTERNAL_SERVER_ERROR);
        }
    }

    @GET
    @Path("/{id}/document")
    @Authenticated
    @SecurityRequirement(name = "jwtAuth")
    @Produces("application/pdf")
    @Operation(summary = "Scarica o visualizza il capitolato tecnico PDF", description = "Restituisce il PDF allegato alla gara se presente.")
    public Response downloadDocument(@Parameter(description = "ID della gara") @PathParam("id") Long id) {
        Tender tender = Tender.findById(id);
        if (tender == null) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }

        // Una bozza non deve essere rivelata a chi non ne è il proprietario
        if ("DRAFT".equalsIgnoreCase(tender.status)
                && !jwt.getName().equalsIgnoreCase(tender.createdByEmail)) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }

        java.nio.file.Path filePath = documentStorageService.resolveDocumentPath(tender.documentStoredName);
        String downloadName = (tender.documentOriginalName != null && !tender.documentOriginalName.isBlank())
                ? tender.documentOriginalName.replace("\"", "")
                : "capitolato-gara-" + id + ".pdf";

        return Response.ok(filePath.toFile(), "application/pdf")
                .header("Content-Disposition", "inline; filename=\"" + downloadName + "\"")
                .build();
    }

    @GET
    @Path("/{id}/audit")
    @RolesAllowed("BUYER")
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Storico Audit Trail della gara (Solo BUYER creatore)", description = "Restituisce il log cronologico delle azioni eseguite sulla gara.")
    public List<AuditLog> getTenderAuditLogs(@Parameter(description = "ID della gara") @PathParam("id") Long id) {
        Tender tender = Tender.findById(id);
        if (tender == null) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }
        verifyOwnership(tender);
        return AuditLog.list("tenderId = ?1 order by createdAt desc", id);
    }

    @GET
    @Path("/{id}/report.csv")
    @RolesAllowed("BUYER")
    @Produces("text/csv; charset=UTF-8")
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Esporta report gara e graduatoria in CSV (Solo BUYER creatore)")
    public Response exportTenderCsvReport(@Parameter(description = "ID della gara") @PathParam("id") Long id) {
        Tender tender = Tender.findById(id);
        if (tender == null) {
            throw new BusinessException("Gara non trovata", Response.Status.NOT_FOUND);
        }
        verifyOwnership(tender);

        List<Bid> bids = Bid.list("tender.id = ?1 order by amount asc", id);
        List<AuditLog> logs = AuditLog.list("tenderId = ?1 order by createdAt asc", id);

        StringBuilder csv = new StringBuilder("\uFEFF");
        csv.append("RIEPILOGO GARA D'APPALTO\n");
        csv.append("ID;Titolo;Stato;Ente;Budget (EUR);Scadenza;Aggiudicatario;Importo Aggiudicato (EUR)\n");
        csv.append(String.format("%d;\"%s\";%s;\"%s\";%s;%s;\"%s\";%s\n\n",
                tender.id,
                escapeCsv(tender.title),
                tender.status,
                escapeCsv(tender.createdByName),
                tender.budget != null ? tender.budget.toPlainString() : "",
                tender.closingDate != null ? tender.closingDate.toString() : "",
                escapeCsv(tender.winningBidderName),
                tender.winningAmount != null ? tender.winningAmount.toPlainString() : ""));

        csv.append("GRADUATORIA OFFERTE\n");
        csv.append("Posizione;Fornitore;Email;Importo (EUR);Data Invio\n");
        for (int i = 0; i < bids.size(); i++) {
            Bid b = bids.get(i);
            csv.append(String.format("%d;\"%s\";%s;%s;%s\n",
                    i + 1,
                    escapeCsv(b.bidderName),
                    b.bidderEmail != null ? b.bidderEmail : "",
                    b.amount != null ? b.amount.toPlainString() : "",
                    b.submissionDate != null ? b.submissionDate.toString() : ""));
        }

        csv.append("\nAUDIT TRAIL OPERAZIONI\n");
        csv.append("Data/Ora;Azione;Utente;Dettagli\n");
        for (AuditLog log : logs) {
            csv.append(String.format("%s;%s;\"%s\";\"%s\"\n",
                    log.createdAt != null ? log.createdAt.toString() : "",
                    log.action,
                    escapeCsv(log.actorName),
                    escapeCsv(log.details)));
        }

        return Response.ok(csv.toString())
                .header("Content-Disposition", "attachment; filename=\"report-gara-" + id + ".csv\"")
                .build();
    }

    private String escapeCsv(String value) {
        return value == null ? "" : value.replace("\"", "\"\"");
    }

    @GET
    @Path("/stats")
    @Authenticated
    @SecurityRequirement(name = "jwtAuth")
    @Operation(summary = "Statistiche e KPI procurement", description = "Restituisce metriche aggregate su gare, volumi aggiudicati, risparmio medio e top fornitori.")
    public TenderStatsDTO getStats() {
        List<Tender> allTenders = Tender.listAll();
        long totalBids = Bid.count();

        long openCount = allTenders.stream().filter(t -> "OPEN".equalsIgnoreCase(t.status)).count();
        long draftCount = allTenders.stream().filter(t -> "DRAFT".equalsIgnoreCase(t.status)).count();
        long closedCount = allTenders.stream().filter(t -> "CLOSED".equalsIgnoreCase(t.status)).count();

        BigDecimal totalOpenBudget = allTenders.stream()
                .filter(t -> "OPEN".equalsIgnoreCase(t.status) && t.budget != null)
                .map(t -> t.budget)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        List<Tender> awardedTenders = allTenders.stream()
                .filter(t -> "CLOSED".equalsIgnoreCase(t.status)
                        && t.winningAmount != null
                        && t.budget != null
                        && t.budget.compareTo(BigDecimal.ZERO) > 0)
                .toList();

        BigDecimal totalAwardedVolume = awardedTenders.stream()
                .map(t -> t.winningAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal totalAwardedBudget = awardedTenders.stream()
                .map(t -> t.budget)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal totalSavingsAmount = totalAwardedBudget.subtract(totalAwardedVolume).max(BigDecimal.ZERO);

        double averageSavingsPercentage = 0.0;
        if (!awardedTenders.isEmpty()) {
            double sumPct = awardedTenders.stream()
                    .mapToDouble(t -> t.budget.subtract(t.winningAmount)
                            .divide(t.budget, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal.valueOf(100))
                            .doubleValue())
                    .sum();
            averageSavingsPercentage = Math.round((sumPct / awardedTenders.size()) * 100.0) / 100.0;
        }

        Map<String, List<Tender>> byWinner = awardedTenders.stream()
                .filter(t -> t.winningBidderName != null && !t.winningBidderName.isBlank())
                .collect(Collectors.groupingBy(t -> t.winningBidderName));

        List<TenderStatsDTO.TopSupplierDTO> topSuppliers = byWinner.entrySet().stream()
                .map(entry -> new TenderStatsDTO.TopSupplierDTO(
                        entry.getKey(),
                        entry.getValue().size(),
                        entry.getValue().stream().map(t -> t.winningAmount).reduce(BigDecimal.ZERO, BigDecimal::add)
                ))
                .sorted(Comparator.comparingLong(TenderStatsDTO.TopSupplierDTO::wonCount).reversed()
                        .thenComparing(TenderStatsDTO.TopSupplierDTO::totalWonVolume, Comparator.reverseOrder()))
                .limit(5)
                .toList();

        return new TenderStatsDTO(
                allTenders.size(),
                openCount,
                draftCount,
                closedCount,
                totalBids,
                totalOpenBudget,
                totalAwardedVolume,
                totalSavingsAmount,
                averageSavingsPercentage,
                topSuppliers
        );
    }
}