package com.tenderflow;

import com.tenderflow.model.Bid;
import com.tenderflow.model.Tender;
import com.tenderflow.service.DomainEventPublisher.BidSaved;
import com.tenderflow.service.TenderLifecycleService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.smallrye.jwt.build.Jwt;
import io.smallrye.reactive.messaging.memory.InMemoryConnector;
import io.smallrye.reactive.messaging.memory.InMemorySink;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.persistence.PersistenceException;
import org.eclipse.microprofile.reactive.messaging.spi.Connector;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
public class TenderResourceTest {

    @Inject
    TenderLifecycleService lifecycleService;

    @Inject
    Event<BidSaved> bidEvents;

    @Inject
    @Connector("smallrye-in-memory")
    InMemoryConnector connector;

    private static final LocalDate FUTURE_DATE = LocalDate.now().plusDays(30);

    private static String buyerToken;
    private static String otherBuyerToken;
    private static String supplierToken;

    @BeforeAll
    public static void setupTokens() {
        buyerToken = Jwt.issuer("https://tenderflow.it/issuer")
                .upn("buyer@tenderflow.it")
                .groups(Set.of("BUYER"))
                .claim("fullName", "Buyer Test Srl")
                .expiresIn(3600)
                .sign();

        otherBuyerToken = Jwt.issuer("https://tenderflow.it/issuer")
                .upn("altro-buyer@tenderflow.it")
                .groups(Set.of("BUYER"))
                .claim("fullName", "Altro Ente SpA")
                .expiresIn(3600)
                .sign();

        supplierToken = Jwt.issuer("https://tenderflow.it/issuer")
                .upn("supplier@tenderflow.it")
                .groups(Set.of("SUPPLIER"))
                .claim("fullName", "Supplier Test SpA")
                .expiresIn(3600)
                .sign();
    }

    @Test
    public void testUnauthenticatedAccessFails() {
        String tenderJson = """
            {
                "title": "Gara Non Autorizzata",
                "budget": 10000.00,
                "status": "OPEN"
            }
            """;

        given()
                .contentType(ContentType.JSON)
                .body(tenderJson)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(401);
    }

    @Test
    public void testGlobalExceptionMapperErrorFormat() {
        given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .when()
                .put("/api/tenders/999999/close")
                .then()
                .statusCode(404)
                .body("status", is(404))
                .body("error", is("Not Found"))
                .body("message", is("Gara non trovata"))
                .body("timestamp", notNullValue());
    }

    @Test
    public void testRoleAccessOwnershipAndCompleteLifecycle() {
        String draftTenderJson = """
            {
                "title": "Gara Cyber Security",
                "description": "Fornitura SOC Managed",
                "budget": 60000.00,
                "closingDate": "%s",
                "status": "DRAFT"
            }
            """.formatted(FUTURE_DATE);

        // 1. SUPPLIER tenta di creare una gara -> 403 Forbidden
        given()
                .auth().oauth2(supplierToken)
                .contentType(ContentType.JSON)
                .body(draftTenderJson)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(403);

        // 2. BUYER crea la gara in bozza (DRAFT) -> 201 Created
        Integer tenderId = given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body(draftTenderJson)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .body("id", notNullValue())
                .body("status", is("DRAFT"))
                .body("createdByEmail", is("buyer@tenderflow.it"))
                .extract()
                .path("id");

        // 3. Altro BUYER tenta di pubblicare la gara non sua -> 403 Forbidden
        given()
                .auth().oauth2(otherBuyerToken)
                .when()
                .put("/api/tenders/" + tenderId + "/publish")
                .then()
                .statusCode(403);

        // 4. BUYER creatore pubblica la gara (DRAFT -> OPEN) -> 200 OK
        given()
                .auth().oauth2(buyerToken)
                .when()
                .put("/api/tenders/" + tenderId + "/publish")
                .then()
                .statusCode(200)
                .body("status", is("OPEN"));

        // 5. SUPPLIER invia prima offerta valida -> 201 Created
        given()
                .auth().oauth2(supplierToken)
                .contentType(ContentType.JSON)
                .body("""
                    { "amount": 45000.00 }
                    """)
                .when()
                .post("/api/tenders/" + tenderId + "/bids")
                .then()
                .statusCode(201)
                .body("bidderName", is("Supplier Test SpA"));

        // 6. SUPPLIER tenta offerta peggiorativa -> 400 Bad Request
        given()
                .auth().oauth2(supplierToken)
                .contentType(ContentType.JSON)
                .body("""
                    { "amount": 48000.00 }
                    """)
                .when()
                .post("/api/tenders/" + tenderId + "/bids")
                .then()
                .statusCode(400);

        // 7. SUPPLIER migliora l'offerta al ribasso -> 200 OK
        given()
                .auth().oauth2(supplierToken)
                .contentType(ContentType.JSON)
                .body("""
                    { "amount": 42000.00 }
                    """)
                .when()
                .post("/api/tenders/" + tenderId + "/bids")
                .then()
                .statusCode(200)
                .body("amount", is(42000.0f));

        // 8. Altro BUYER tenta di chiudere la gara non sua -> 403 Forbidden
        given()
                .auth().oauth2(otherBuyerToken)
                .when()
                .put("/api/tenders/" + tenderId + "/close")
                .then()
                .statusCode(403);

        // 9. BUYER creatore chiude la gara -> 200 OK con aggiudicazione
        given()
                .auth().oauth2(buyerToken)
                .when()
                .put("/api/tenders/" + tenderId + "/close")
                .then()
                .statusCode(200)
                .body("winningBid.bidderName", is("Supplier Test SpA"))
                .body("winningBid.amount", is(42000.0f));
    }

    @Test
    public void testSchedulerClosesExpiredTenders() {
        String expiredTenderJson = """
            {
                "title": "Gara Manutenzione Scaduta",
                "description": "Test chiusura automatica scheduler",
                "budget": 20000.00,
                "closingDate": "2020-01-01",
                "status": "OPEN"
            }
            """;

        Integer tenderId = given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body(expiredTenderJson)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        int closed = lifecycleService.closeExpiredTenders();
        assertTrue(closed >= 1);

        given()
                .auth().oauth2(buyerToken)
                .queryParam("title", "Gara Manutenzione Scaduta")
                .when()
                .get("/api/tenders")
                .then()
                .statusCode(200)
                .body("[0].id", is(tenderId))
                .body("[0].status", is("CLOSED"));
    }

    @Test
    public void testUploadAndDownloadTenderPdfDocument() {
        String tenderJson = """
            {
                "title": "Gara Infrastruttura Cloud",
                "description": "Gara con capitolato PDF",
                "budget": 90000.00,
                "closingDate": "%s",
                "status": "OPEN"
            }
            """.formatted(FUTURE_DATE);

        Integer tenderId = given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body(tenderJson)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        byte[] fakePdfBytes = "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        // Altro buyer non può caricare il capitolato -> 403 Forbidden
        given()
                .auth().oauth2(otherBuyerToken)
                .multiPart("file", "capitolato-abusivo.pdf", fakePdfBytes, "application/pdf")
                .when()
                .post("/api/tenders/" + tenderId + "/document")
                .then()
                .statusCode(403);

        // Buyer proprietario carica il capitolato PDF -> 200 OK
        given()
                .auth().oauth2(buyerToken)
                .multiPart("file", "capitolato-tecnico.pdf", fakePdfBytes, "application/pdf")
                .when()
                .post("/api/tenders/" + tenderId + "/document")
                .then()
                .statusCode(200)
                .body("documentOriginalName", is("capitolato-tecnico.pdf"));

        // Download del PDF -> 200 OK application/pdf
        given()
                .auth().oauth2(supplierToken)
                .when()
                .get("/api/tenders/" + tenderId + "/document")
                .then()
                .statusCode(200)
                .contentType("application/pdf");
    }

    @Test
    public void testProcurementAnalyticsStats() {
        given()
                .auth().oauth2(buyerToken)
                .when()
                .get("/api/tenders/stats")
                .then()
                .statusCode(200)
                .body("totalTenders", notNullValue())
                .body("averageSavingsPercentage", notNullValue());
    }

    @Test
    public void testAuditTrailAndCsvReportExport() {
        String tenderJson = """
            {
                "title": "Gara Audit e Report",
                "description": "Verifica log tracciabilita ed export CSV",
                "budget": 30000.00,
                "closingDate": "%s",
                "status": "OPEN"
            }
            """.formatted(FUTURE_DATE);

        Integer tenderId = given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body(tenderJson)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        // Verifica Audit Trail -> almeno l'evento CREATED presente
        given()
                .auth().oauth2(buyerToken)
                .when()
                .get("/api/tenders/" + tenderId + "/audit")
                .then()
                .statusCode(200)
                .body("[0].action", is("CREATED"));

        // Verifica Export CSV -> 200 OK text/csv con intestazione
        given()
                .auth().oauth2(buyerToken)
                .when()
                .get("/api/tenders/" + tenderId + "/report.csv")
                .then()
                .statusCode(200)
                .contentType("text/csv;charset=UTF-8");
    }

    @Test
    public void testReadEndpointsRequireAuthentication() {
        for (String path : new String[]{"/api/tenders", "/api/tenders/stats", "/api/tenders/1/document"}) {
            given().when().get(path).then().statusCode(401);
        }
    }

    @Test
    public void testClientCannotSetAwardFields() {
        given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body("""
                    {
                        "title": "Gara con campi abusivi",
                        "budget": 1000.00,
                        "status": "DRAFT",
                        "winningBidderName": "Fornitore Falso",
                        "winningAmount": 1.00
                    }
                    """)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .body("winningBidderName", nullValue())
                .body("winningAmount", nullValue());
    }

    @Test
    public void testDraftDocumentIsHiddenFromOtherUsers() {
        Integer tenderId = given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body("""
                    { "title": "Bozza riservata", "budget": 1000.00, "status": "DRAFT" }
                    """)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        byte[] pdf = "%PDF-1.4\n%%EOF".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        given()
                .auth().oauth2(buyerToken)
                .multiPart("file", "bozza.pdf", pdf, "application/pdf")
                .when()
                .post("/api/tenders/" + tenderId + "/document")
                .then()
                .statusCode(200);

        given().auth().oauth2(supplierToken).when().get("/api/tenders/" + tenderId + "/document")
                .then().statusCode(404);
        given().auth().oauth2(buyerToken).when().get("/api/tenders/" + tenderId + "/document")
                .then().statusCode(200);
    }

    @Test
    public void testSimultaneousFirstBidsCreateOnlyOneBid() throws Exception {
        Integer tenderId = given()
                .auth().oauth2(buyerToken)
                .contentType(ContentType.JSON)
                .body("""
                    { "title": "Gara invii simultanei", "budget": 50000.00, "status": "OPEN" }
                    """)
                .when()
                .post("/api/tenders")
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        // Lo stesso importo inviato 8 volte insieme, come con un doppio clic o un retry di rete
        int requests = 8;
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        List<Integer> statuses = new ArrayList<>();
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return given()
                            .auth().oauth2(supplierToken)
                            .contentType(ContentType.JSON)
                            .body("{ \"amount\": 40000.00 }")
                            .when()
                            .post("/api/tenders/" + tenderId + "/bids")
                            .statusCode();
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        // Una sola creata; le altre 409 (vincolo) o 400 (offerta non migliorativa), mai 500
        assertEquals(1, Collections.frequency(statuses, 201), statuses.toString());
        assertTrue(statuses.stream().allMatch(s -> s == 201 || s == 409 || s == 400), statuses.toString());

        given()
                .auth().oauth2(buyerToken)
                .when()
                .get("/api/tenders/" + tenderId + "/bids")
                .then()
                .statusCode(200)
                .body("size()", is(1));
    }

    @Test
    public void testDatabaseRejectsDuplicateBid() {
        Long tenderId = QuarkusTransaction.requiringNew().call(() -> {
            Tender tender = new Tender();
            tender.title = "Gara vincolo unico";
            tender.budget = new BigDecimal("1000.00");
            tender.status = "OPEN";
            tender.persist();
            newBid(tender, "900.00").persist();
            return tender.id;
        });

        assertThrows(PersistenceException.class, () -> QuarkusTransaction.requiringNew().run(() -> {
            Tender tender = Tender.findById(tenderId);
            newBid(tender, "800.00").persistAndFlush();
        }));

        long saved = QuarkusTransaction.requiringNew().call(() -> Bid.count("tender.id", tenderId));
        assertEquals(1L, saved);
    }

    @Test
    public void testKafkaEventIsSentOnlyAfterCommit() throws Exception {
        InMemorySink<Bid> sink = connector.sink("bid-events-out");
        sink.clear();

        // Transazione annullata: l'evento non deve partire
        assertThrows(IllegalStateException.class, () -> QuarkusTransaction.requiringNew().run(() -> {
            bidEvents.fire(new BidSaved(newBid(null, "500.00")));
            throw new IllegalStateException("rollback simulato");
        }));

        // Transazione confermata: l'evento parte, ma solo dopo il commit
        QuarkusTransaction.requiringNew().run(() -> {
            bidEvents.fire(new BidSaved(newBid(null, "400.00")));
            assertEquals(0, sink.received().size(), "Evento inviato prima del commit");
        });

        for (int i = 0; i < 50 && sink.received().isEmpty(); i++) {
            Thread.sleep(100);
        }
        assertEquals(1, sink.received().size());
        assertEquals(new BigDecimal("400.00"), sink.received().get(0).getPayload().amount);
    }

    private static Bid newBid(Tender tender, String amount) {
        Bid bid = new Bid();
        bid.tender = tender;
        bid.bidderEmail = "supplier@tenderflow.it";
        bid.bidderName = "Supplier Test SpA";
        bid.amount = new BigDecimal(amount);
        return bid;
    }
}
