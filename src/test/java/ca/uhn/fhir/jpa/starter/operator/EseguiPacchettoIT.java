package ca.uhn.fhir.jpa.starter.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Composition;
import org.hl7.fhir.r4.model.Condition;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.DocumentReference;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.Location;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.OperationDefinition;
import org.hl7.fhir.r4.model.Organization;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Practitioner;
import org.hl7.fhir.r4.model.PractitionerRole;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Resource;
import org.hl7.fhir.r4.model.StringType;
import org.hl7.fhir.r4.model.ValueSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.starter.Application;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.client.api.ServerValidationModeEnum;

/**
 * Test di caratterizzazione di $esegui-pacchetto.
 *
 * Il dataset copre i casi in cui le ottimizzazioni (risorse principali gia'
 * elaborate, riuso dell'Encounter incluso, cache delle read e dei fallback)
 * potrebbero cambiare il risultato:
 * - una Condition che corrisponde a due codici (elaborata due volte);
 * - Encounter condivisi tra risorse diverse ed Encounter diversi tra loro;
 * - Practitioner/Organization/Location condivisi tra Encounter diversi;
 * - risorse con Composition collegata (via _revinclude) e senza (fallback);
 * - Encounter richiesti come risorsa principale dopo essere gia' stati
 *   raccolti come contesto di altre risorse.
 *
 * Il Bundle deve contenere esattamente le stesse risorse, nello stesso ordine,
 * del codice originale.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { Application.class }, properties = {
        "spring.datasource.url=jdbc:h2:mem:pacchetto",
        "hapi.fhir.cr_enabled=false",
        "hapi.fhir.fhir_version=r4",
        // Stesso formato proposto per l'access log: verifica che ${processingTimeMillis} venga risolto
        "hapi.fhir.logger.format=Operation[${operationType} ${operationName}] Time[${processingTimeMillis}ms]"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EseguiPacchettoIT {

    private static final String CF = "RSSMRA80A01H501U";
    private static final String CF_SYSTEM = "http://hl7.it/sid/codiceFiscale";
    private static final String COND_SYSTEM = "http://example.org/cond";
    private static final String OBS_SYSTEM = "http://loinc.org";
    private static final String PACCHETTO = "pacchetto-test";
    private static final String PUBLISHER = "publisher-test";

    /** Risultato dell'ultima esecuzione, utile per confronti manuali. */
    private static final Path RESULT_FILE = Path.of("target", "pacchetto-result.txt");

    @LocalServerPort
    private int port;

    private IGenericClient client;

    @BeforeAll
    void setUp() {
        FhirContext ctx = FhirContext.forR4();
        ctx.getRestfulClientFactory().setServerValidationMode(ServerValidationModeEnum.NEVER);
        ctx.getRestfulClientFactory().setSocketTimeout(120_000);
        client = ctx.newRestfulGenericClient("http://localhost:" + port + "/fhir/");
        loadDataset();
    }

    @Test
    void eseguiPacchettoRestituisceIlGrafoAtteso() throws Exception {
        Bundle result = execute();
        List<String> keys = result.getEntry().stream()
                .map(e -> e.getResource().getResourceType().name() + "/" + label(e.getResource()))
                .collect(Collectors.toList());

        Files.createDirectories(RESULT_FILE.getParent());
        Files.write(RESULT_FILE, keys, StandardCharsets.UTF_8);

        // Nessun duplicato e nessun Patient
        assertEquals(keys.size(), keys.stream().distinct().count(), "Entry duplicate nel Bundle: " + keys);
        assertTrue(keys.stream().noneMatch(k -> k.startsWith("Patient/")), "Patient nel Bundle: " + keys);

        // Risorse principali
        assertTrue(keys.containsAll(List.of("Condition/C1", "Condition/C2", "Condition/C3", "Condition/C4",
                "Observation/O1", "Encounter/E1", "Encounter/E2")), keys.toString());
        // Observation per codice: solo la piu' recente (O1), non l'occorrenza piu' vecchia O0
        assertTrue(!keys.contains("Observation/O0"), "Observation non piu' recente nel Bundle: " + keys);
        // Contesto encounter (condiviso e non)
        assertTrue(keys.containsAll(List.of("Location/LOC1", "Location/LOC2", "Organization/ORG1",
                "PractitionerRole/ROLE1", "Practitioner/PR1")), keys.toString());
        // Documenti collegati alla risorsa: via _revinclude
        assertTrue(keys.containsAll(List.of("Composition/COMP1", "DocumentReference/DR2")), keys.toString());
        // Documenti NON collegati (solo stesso Encounter/paziente): oggi i fallback
        // falliscono sempre con HAPI-1243 (ReferenceParam("Patient", id) interpretato
        // come chain "subject.Patient"), quindi non entrano nel Bundle.
        assertTrue(!keys.contains("Composition/COMP2") && !keys.contains("DocumentReference/DR1"), keys.toString());

        assertEquals(EXPECTED, keys, "Il Bundle e' cambiato rispetto alla baseline");
    }

    @Test
    void esecuzioniRipetuteSonoStabili() {
        List<String> first = keysOf(execute());
        List<String> second = keysOf(execute());
        assertEquals(first, second);
    }

    // ---------------------------------------------------------------------
    // Ordine atteso (baseline del codice originale)
    // ---------------------------------------------------------------------

    /** Ottenuto eseguendo il test sul codice originale (commit f626a8e). */
    private static final List<String> EXPECTED = List.of(
            "Condition/C1", "Composition/COMP1", "Encounter/E1", "DocumentReference/DR2",
            "Organization/ORG1", "Location/LOC1", "Practitioner/PR1", "PractitionerRole/ROLE1",
            "Condition/C2", "Condition/C4", "Condition/C3", "Encounter/E2", "Location/LOC2",
            "Observation/O1");

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private Bundle execute() {
        Parameters in = new Parameters();
        in.addParameter().setName("code").setValue(new StringType(PACCHETTO));
        in.addParameter().setName("publisher").setValue(new StringType(PUBLISHER));
        in.addParameter().setName("codiceFiscale").setValue(new StringType(CF));
        return client.operation().onServer().named("$esegui-pacchetto")
                .withParameters(in).returnResourceType(Bundle.class).execute();
    }

    private List<String> keysOf(Bundle bundle) {
        return bundle.getEntry().stream()
                .map(e -> e.getResource().getResourceType().name() + "/" + label(e.getResource()))
                .collect(Collectors.toList());
    }

    /** Usa l'identifier "label" per avere chiavi stabili indipendenti dagli id generati. */
    private String label(Resource r) {
        return r.getMeta().getTag().stream()
                .filter(t -> "urn:test:label".equals(t.getSystem()))
                .map(Coding::getCode)
                .findFirst()
                .orElse(r.getIdElement().getIdPart());
    }

    private <T extends Resource> Reference create(T resource, String label) {
        resource.getMeta().addTag("urn:test:label", label, null);
        IBaseResource created = client.create().resource(resource).execute().getResource();
        String id = created != null
                ? created.getIdElement().toUnqualifiedVersionless().getValue()
                : null;
        if (id == null) {
            throw new IllegalStateException("Creazione fallita per " + label);
        }
        return new Reference(id);
    }

    private void loadDataset() {
        Patient patient = new Patient();
        patient.addIdentifier().setSystem(CF_SYSTEM).setValue(CF);
        Reference p = create(patient, "P");

        Reference org1 = create(new Organization().setName("ORG1"), "ORG1");
        Location loc1 = new Location().setName("LOC1");
        loc1.setManagingOrganization(org1);
        Reference loc1Ref = create(loc1, "LOC1");
        Reference loc2Ref = create(new Location().setName("LOC2"), "LOC2");

        Reference pr1 = create(new Practitioner(), "PR1");
        PractitionerRole role1 = new PractitionerRole();
        role1.setPractitioner(pr1);
        role1.setOrganization(org1);
        role1.addLocation(loc1Ref);
        Reference role1Ref = create(role1, "ROLE1");

        // E1: LOC1 + ORG1 + ROLE1 ; E2: LOC1 + LOC2 + ORG1 + PR1 (contesto condiviso)
        Encounter e1 = new Encounter();
        e1.setStatus(Encounter.EncounterStatus.FINISHED);
        e1.setSubject(p);
        e1.addLocation().setLocation(loc1Ref);
        e1.setServiceProvider(org1);
        e1.addParticipant().setIndividual(role1Ref);
        e1.getPeriod().setStartElement(new DateTimeType("2024-01-10"));
        Reference e1Ref = create(e1, "E1");

        Encounter e2 = new Encounter();
        e2.setStatus(Encounter.EncounterStatus.FINISHED);
        e2.setSubject(p);
        e2.addLocation().setLocation(loc1Ref);
        e2.addLocation().setLocation(loc2Ref);
        e2.setServiceProvider(org1);
        e2.addParticipant().setIndividual(pr1);
        e2.getPeriod().setStartElement(new DateTimeType("2024-02-10"));
        Reference e2Ref = create(e2, "E2");

        // Condition: C1 (A, E1), C2 (A+B, E1 -> elaborata due volte), C3 (B, E2), C4 (A, senza encounter)
        Reference c1 = create(condition(p, e1Ref, "2024-01-11", "A"), "C1");
        create(condition(p, e1Ref, "2024-01-12", "A", "B"), "C2");
        create(condition(p, e2Ref, "2024-02-11", "B"), "C3");
        create(condition(p, null, "2024-03-01", "A"), "C4");

        // Observation: O0 (L1, piu' vecchia, creata per prima), O1 (L1, E2), O2 (L2 non richiesto).
        // Per il codice L1 deve tornare la piu' recente per data clinica (O1), non la prima trovata.
        create(observation(p, e1Ref, "2023-06-01", "L1"), "O0");
        create(observation(p, e2Ref, "2024-02-12", "L1"), "O1");
        create(observation(p, e1Ref, "2024-01-13", "L2"), "O2");

        // COMP1 referenzia C1 (trovata via _revinclude); COMP2 solo su E2 (trovata via fallback)
        Composition comp1 = composition(p, e1Ref, "2024-01-15");
        comp1.addSection().addEntry(c1);
        comp1.addAuthor(role1Ref);
        create(comp1, "COMP1");
        create(composition(p, e2Ref, "2024-02-15"), "COMP2");

        // DR2 ha context.related -> C1 (via _revinclude); DR1 solo su E2 (via fallback)
        DocumentReference dr1 = docRef(p, e2Ref);
        create(dr1, "DR1");
        DocumentReference dr2 = docRef(p, null);
        dr2.getContext().addRelated(c1);
        create(dr2, "DR2");

        client.create().resource(operationDefinition()).execute();
    }

    private Condition condition(Reference p, Reference enc, String recorded, String... codes) {
        Condition c = new Condition();
        c.setSubject(p);
        if (enc != null) {
            c.setEncounter(enc);
        }
        CodeableConcept cc = new CodeableConcept();
        for (String code : codes) {
            cc.addCoding().setSystem(COND_SYSTEM).setCode(code);
        }
        c.setCode(cc);
        c.setRecordedDateElement(new DateTimeType(recorded));
        return c;
    }

    private Observation observation(Reference p, Reference enc, String date, String code) {
        Observation o = new Observation();
        o.setStatus(Observation.ObservationStatus.FINAL);
        o.setSubject(p);
        o.setEncounter(enc);
        o.getCode().addCoding().setSystem(OBS_SYSTEM).setCode(code);
        o.setEffective(new DateTimeType(date));
        return o;
    }

    private Composition composition(Reference p, Reference enc, String date) {
        Composition c = new Composition();
        c.setStatus(Composition.CompositionStatus.FINAL);
        c.getType().addCoding().setSystem(OBS_SYSTEM).setCode("60591-5");
        c.setSubject(p);
        c.setEncounter(enc);
        c.setDateElement(new DateTimeType(date));
        c.setTitle("doc");
        return c;
    }

    private DocumentReference docRef(Reference p, Reference enc) {
        DocumentReference d = new DocumentReference();
        d.setStatus(Enumerations.DocumentReferenceStatus.CURRENT);
        d.setSubject(p);
        if (enc != null) {
            d.getContext().addEncounter(enc);
        }
        d.addContent().getAttachment().setUrl("http://example.org/doc");
        return d;
    }

    private OperationDefinition operationDefinition() {
        OperationDefinition od = new OperationDefinition();
        od.setName(PACCHETTO);
        od.setCode(PACCHETTO);
        od.setPublisher(PUBLISHER);
        od.setStatus(Enumerations.PublicationStatus.ACTIVE);
        od.setKind(OperationDefinition.OperationKind.OPERATION);
        od.setSystem(true);
        od.setType(false);
        od.setInstance(false);

        ValueSet types = new ValueSet();
        types.setId("vs-resource-types");
        ValueSet.ConceptSetComponent ti = types.getCompose().addInclude();
        ti.addConcept().setCode("Condition");
        ti.addConcept().setCode("Observation");
        ti.addConcept().setCode("Encounter"); // nessun ValueSet di codici -> fallback "ultime risorse"
        od.addContained(types);

        ValueSet condCodes = new ValueSet();
        condCodes.setId("Condition-code");
        ValueSet.ConceptSetComponent ci = condCodes.getCompose().addInclude().setSystem(COND_SYSTEM);
        ci.addConcept().setCode("A");
        ci.addConcept().setCode("B");
        od.addContained(condCodes);

        ValueSet obsCodes = new ValueSet();
        obsCodes.setId("Observation-code");
        obsCodes.getCompose().addInclude().setSystem(OBS_SYSTEM).addConcept().setCode("L1");
        od.addContained(obsCodes);

        return od;
    }
}
