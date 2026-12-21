package ca.uhn.fhir.jpa.starter.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.AllergyIntolerance;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Composition;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.DocumentReference;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.Medication;
import org.hl7.fhir.r4.model.MedicationStatement;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Procedure;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Resource;
import org.hl7.fhir.r4.model.StringType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.starter.Application;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.client.api.ServerValidationModeEnum;
import ca.uhn.fhir.rest.server.RestfulServer;

/**
 * Verifica che l'ottimizzazione di {@code $dati-clinici-disponibili} restituisca lo stesso risultato
 * della versione originale (copiata in {@link DatiCliniciDisponibiliProviderOriginal} ed esposta come
 * {@code $dati-clinici-disponibili-originale}), sugli stessi dati:
 * <ul>
 * <li>stesse risorse "match", nello stesso ordine e con lo stesso codice (= stessa List finale del Query);</li>
 * <li>per ogni risorsa "match", gli stessi documenti collegati (cio' che usa il filtro di visibilita' del Query).</li>
 * </ul>
 * Dataset: piu' di 10 risorse per codice (piu' pagine della versione originale), risorse senza codice,
 * Composition con piu' risorse, DocumentReference collegate sia alla Composition sia direttamente alla
 * risorsa, risorse senza documenti, filtro per tipo e per periodo.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { Application.class }, properties = {
        "spring.datasource.url=jdbc:h2:mem:dcd",
        "hapi.fhir.cr_enabled=false",
        "hapi.fhir.fhir_version=r4"
})
@Import(DatiCliniciDisponibiliProviderOriginal.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatiCliniciDisponibiliIT {

    private static final String CF = "BNCLRA70A41H501Z";
    private static final String CF_SYSTEM = "urn:oid:2.16.840.1.113883.2.9.4.3.2";
    private static final String LOINC = "http://loinc.org";
    private static final String PROC = "http://example.org/proc";

    @LocalServerPort
    private int port;

    @Autowired
    private RestfulServer restfulServer;

    @Autowired
    private DatiCliniciDisponibiliProviderOriginal original;

    private IGenericClient client;

    @BeforeAll
    void setUp() {
        restfulServer.registerProvider(original);
        FhirContext ctx = FhirContext.forR4();
        ctx.getRestfulClientFactory().setServerValidationMode(ServerValidationModeEnum.NEVER);
        ctx.getRestfulClientFactory().setSocketTimeout(120_000);
        client = ctx.newRestfulGenericClient("http://localhost:" + port + "/fhir/");
        loadDataset();
    }

    @Test
    void tuttiITipiStessoRisultato() {
        assertSameResult(null, null, null);
    }

    @Test
    void perTipoStessoRisultato() {
        for (String t : List.of("Observation", "Procedure", "Condition", "Immunization", "AllergyIntolerance",
                "MedicationStatement")) {
            assertSameResult(t, null, null);
        }
    }

    @Test
    void perPeriodoStessoRisultato() {
        assertSameResult(null, "2023-01-01", "2023-12-31");
        assertSameResult("Observation", "2024-01-01", null);
    }

    // ---------------------------------------------------------------------

    private void assertSameResult(String resourceType, String from, String to) {
        Bundle expected = execute("$dati-clinici-disponibili-originale", resourceType, from, to);
        Bundle actual = execute("$dati-clinici-disponibili", resourceType, from, to);
        String ctx = "resourceType=" + resourceType + " periodo=" + from + ".." + to;

        assertEquals(matches(expected), matches(actual), "Risorse match diverse (" + ctx + ")");
        assertEquals(documentsByMatch(expected), documentsByMatch(actual), "Documenti diversi (" + ctx + ")");
        assertEquals(queryList(expected), queryList(actual), "List finale del Query diversa (" + ctx + ")");
        assertEquals(expected.getTotal(), actual.getTotal(), "total diverso (" + ctx + ")");
        assertTrue(actual.getEntry().size() <= expected.getEntry().size(), "Bundle piu' grande (" + ctx + ")");
    }

    /**
     * List finale come la costruisce il Query (FHIRSRV.createDatiCliniciDisponibili): una voce per risorsa
     * con primo coding valorizzato, Composition/DocumentReference escluse.
     */
    private List<String> queryList(Bundle b) {
        List<String> out = new ArrayList<>();
        for (Bundle.BundleEntryComponent e : b.getEntry()) {
            Resource r = e.getResource();
            if (r instanceof Composition || r instanceof DocumentReference) {
                continue;
            }
            Coding c = primaryCoding(r);
            if (c != null && c.hasCode()) {
                out.add(r.getResourceType().name() + " " + c.getSystem() + "|" + c.getCode() + " " + c.getDisplay());
            }
        }
        return out;
    }

    private static Coding primaryCoding(Resource r) {
        CodeableConcept cc = null;
        if (r instanceof Observation o) {
            cc = o.getCode();
        } else if (r instanceof Procedure p) {
            cc = p.getCode();
        } else if (r instanceof AllergyIntolerance a) {
            cc = a.getCode();
        } else if (r instanceof MedicationStatement m && m.hasMedicationCodeableConcept()) {
            cc = m.getMedicationCodeableConcept();
        }
        return cc != null && cc.hasCoding() ? cc.getCodingFirstRep() : null;
    }

    private Bundle execute(String operation, String resourceType, String from, String to) {
        Parameters in = new Parameters();
        in.addParameter().setName("patientValue").setValue(new StringType(CF));
        if (resourceType != null) {
            in.addParameter().setName("resourceType").setValue(new StringType(resourceType));
        }
        if (from != null) {
            in.addParameter().setName("dateFrom").setValue(new DateType(from));
        }
        if (to != null) {
            in.addParameter().setName("dateTo").setValue(new DateType(to));
        }
        return client.operation().onServer().named(operation).withParameters(in)
                .returnResourceType(Bundle.class).execute();
    }

    /** Risorse match nell'ordine del Bundle, con il codice (= voci della List del Query). */
    private List<String> matches(Bundle b) {
        return b.getEntry().stream()
                .filter(e -> e.getSearch().getMode() == Bundle.SearchEntryMode.MATCH)
                .map(e -> key(e.getResource()) + " " + codeOf(e.getResource()))
                .collect(Collectors.toList());
    }

    /**
     * Per ogni risorsa match con codice (le uniche che producono una voce nella List del Query):
     * Composition che la referenziano e DocumentReference collegate.
     */
    private Map<String, String> documentsByMatch(Bundle b) {
        List<Resource> res = b.getEntry().stream().map(Bundle.BundleEntryComponent::getResource).toList();
        Map<String, String> out = new LinkedHashMap<>();
        for (Bundle.BundleEntryComponent e : b.getEntry()) {
            if (e.getSearch().getMode() != Bundle.SearchEntryMode.MATCH) {
                continue;
            }
            Coding primary = primaryCoding(e.getResource());
            if (primary == null || !primary.hasCode()) {
                continue;
            }
            String k = key(e.getResource());
            TreeSet<String> comps = new TreeSet<>();
            for (Resource r : res) {
                if (r instanceof Composition c && sectionRefs(c.getSection()).contains(k)) {
                    comps.add(key(c));
                }
            }
            TreeSet<String> docs = new TreeSet<>();
            for (Resource r : res) {
                if (r instanceof DocumentReference d) {
                    boolean linked = d.getContext().getRelated().stream()
                            .map(x -> norm(x.getReference()))
                            .anyMatch(x -> x.equals(k) || comps.contains(x));
                    if (linked) {
                        // id + security label + eventi: quello che legge il filtro di visibilita' del Query
                        TreeSet<String> labels = new TreeSet<>();
                        d.getSecurityLabel().forEach(cc -> cc.getCoding().forEach(c -> labels.add("sec:" + c.getCode())));
                        d.getContext().getEvent().forEach(cc -> cc.getCoding().forEach(c -> labels.add("evt:" + c.getCode())));
                        docs.add(key(d) + labels);
                    }
                }
            }
            out.put(k, comps + " " + docs);
        }
        return out;
    }

    private List<String> sectionRefs(List<Composition.SectionComponent> sections) {
        List<String> refs = new ArrayList<>();
        for (Composition.SectionComponent s : sections) {
            s.getEntry().forEach(x -> refs.add(norm(x.getReference())));
            refs.addAll(sectionRefs(s.getSection()));
        }
        return refs;
    }

    private static String norm(String ref) {
        String[] p = ref.split("/_history")[0].split("/");
        return p.length >= 2 ? p[p.length - 2] + "/" + p[p.length - 1] : ref;
    }

    private static String key(Resource r) {
        return r.getResourceType().name() + "/" + r.getIdElement().getIdPart();
    }

    private static String codeOf(Resource r) {
        if (r instanceof Observation o && o.hasCode()) {
            return o.getCode().getCodingFirstRep().getCode();
        }
        if (r instanceof Procedure p && p.hasCode()) {
            return p.getCode().getCodingFirstRep().getCode();
        }
        return "-";
    }

    // ---------------------------------------------------------------------
    // Dataset
    // ---------------------------------------------------------------------

    private Reference create(Resource r) {
        IBaseResource created = client.create().resource(r).execute().getResource();
        return new Reference(created.getIdElement().toUnqualifiedVersionless().getValue());
    }

    private void loadDataset() {
        Patient p = new Patient();
        p.addIdentifier().setSystem(CF_SYSTEM).setValue(CF);
        Reference pat = create(p);

        // 24 documenti: ognuno con 2 Observation (glicemia e un codice che cambia ogni 3 documenti),
        // 1 Procedure (2 codici alternati), 1 Observation senza codice ogni 4 documenti,
        // 1 AllergyIntolerance senza code (sostanza solo in reaction.substance, come gli LDO) e
        // 1 MedicationStatement con medicationReference (senza codice): oltre 20 risorse per tipo
        for (int i = 0; i < 24; i++) {
            String date = String.format("%d-%02d-15", 2022 + i / 12, (i % 12) + 1);
            List<Reference> refs = new ArrayList<>();
            refs.add(create(observation(pat, "2339-0", date)));
            refs.add(create(observation(pat, "LAB-" + (i / 3), date)));
            refs.add(create(procedure(pat, (i % 2 == 0) ? "P1" : "P2", date)));
            if (i % 4 == 0) {
                refs.add(create(observation(pat, null, date)));
            }
            refs.add(create(allergyWithoutCode(pat, date)));
            refs.add(create(medicationStatementByReference(pat, date)));
            if (i % 6 == 0) {
                refs.add(create(allergyWithCode(pat, "ALG-" + (i / 12), date)));
            }
            Composition comp = new Composition();
            comp.setStatus(Composition.CompositionStatus.FINAL);
            comp.getType().addCoding().setSystem(LOINC).setCode("11502-2");
            comp.setSubject(pat);
            comp.setDateElement(new DateTimeType(date));
            comp.setTitle("doc " + i);
            Composition.SectionComponent s = comp.addSection();
            refs.forEach(s::addEntry);
            Reference compRef = create(comp);

            DocumentReference dr = new DocumentReference();
            dr.setStatus(Enumerations.DocumentReferenceStatus.CURRENT);
            dr.setSubject(pat);
            dr.getContext().addRelated(compRef);
            if (i % 5 == 0) {
                dr.getContext().addRelated(refs.get(0)); // anche collegamento diretto alla risorsa
            }
            // security label e P81 su alcuni documenti: devono arrivare identici al filtro del Query
            if (i % 7 == 0) {
                dr.addSecurityLabel().addCoding().setSystem(EVENT_OID).setCode("P99");
            }
            if (i % 9 == 0) {
                dr.addSecurityLabel().addCoding().setSystem(EVENT_OID).setCode("P98");
            }
            if (i % 11 == 0) {
                dr.getContext().addEvent().addCoding().setSystem(EVENT_OID).setCode("P81");
            }
            dr.addContent().getAttachment().setUrl("http://example.org/doc/" + i);
            create(dr);
        }
        // risorse senza nessun documento
        create(observation(pat, "SOLO-1", "2025-03-01"));
        create(procedure(pat, "P3", "2025-03-02"));

        // 30 codici distinti, ognuno in un proprio documento: la ricerca raggruppata dei documenti deve
        // restituirne piu' del page size di default del server (20), altrimenti alcuni codici perdono i
        // documenti e il filtro del Query li toglie dalla lista
        for (int i = 0; i < 30; i++) {
            String date = String.format("2026-%02d-%02d", (i % 12) + 1, (i % 27) + 1);
            Reference obs = create(observation(pat, "MANY-" + i, date));
            Composition comp = new Composition();
            comp.setStatus(Composition.CompositionStatus.FINAL);
            comp.getType().addCoding().setSystem(LOINC).setCode("11502-2");
            comp.setSubject(pat);
            comp.setDateElement(new DateTimeType(date));
            comp.setTitle("many " + i);
            comp.addSection().addEntry(obs);
            Reference compRef = create(comp);
            DocumentReference dr = new DocumentReference();
            dr.setStatus(Enumerations.DocumentReferenceStatus.CURRENT);
            dr.setSubject(pat);
            dr.getContext().addRelated(compRef);
            dr.addContent().getAttachment().setUrl("http://example.org/many/" + i);
            create(dr);
        }

        // Casi limite della chiave di codice (insieme ordinato di tutti i system|code della risorsa)
        create(observationCodings(pat, "2025-04-01", "http://a|X", "http://b|Y"));
        create(observationCodings(pat, "2025-04-02", "http://b|Y", "http://a|X")); // stessa chiave, altro ordine
        create(observationCodings(pat, "2025-04-03", "http://a|X"));                // chiave diversa
        create(observationCodings(pat, "2025-04-04", "|SENZA-SYSTEM"));             // coding senza system
        create(observationCodings(pat, "2025-04-05", "http://solo-system|"));      // coding senza code
        Observation onlyText = observation(pat, null, "2025-04-06");
        onlyText.getCode().setText("Solo testo");                                   // chiave da testo
        create(onlyText);
        create(observationCodings(pat, "2025-04-07", "http://loinc.org|2339-0", "http://altro|G"));
    }

    private static final String EVENT_OID = "urn:oid:2.16.840.1.113883.2.9.3.3.6.1.3";

    private Observation observationCodings(Reference p, String date, String... systemPipeCode) {
        Observation o = new Observation();
        o.setStatus(Observation.ObservationStatus.FINAL);
        o.setSubject(p);
        for (String sc : systemPipeCode) {
            String[] parts = sc.split("\\|", -1);
            Coding c = o.getCode().addCoding();
            if (!parts[0].isEmpty()) {
                c.setSystem(parts[0]);
            }
            if (!parts[1].isEmpty()) {
                c.setCode(parts[1]);
            }
        }
        o.setEffective(new DateTimeType(date));
        return o;
    }

    private Observation observation(Reference p, String code, String date) {
        Observation o = new Observation();
        o.setStatus(Observation.ObservationStatus.FINAL);
        o.setSubject(p);
        if (code != null) {
            o.getCode().addCoding().setSystem(LOINC).setCode(code);
        } else {
            o.getCode().setText("");
        }
        o.setEffective(new DateTimeType(date));
        return o;
    }

    private AllergyIntolerance allergyWithoutCode(Reference p, String date) {
        AllergyIntolerance a = new AllergyIntolerance();
        a.setPatient(p);
        a.addReaction().getSubstance().addCoding().setSystem("urn:oid:2.16.840.1.113883.2.9.77.22.11.2")
                .setCode("260152009").setDisplay("Peli di gatto");
        a.setOnset(new DateTimeType(date));
        return a;
    }

    private AllergyIntolerance allergyWithCode(Reference p, String code, String date) {
        AllergyIntolerance a = new AllergyIntolerance();
        a.setPatient(p);
        a.getCode().addCoding().setSystem(LOINC).setCode(code);
        a.setOnset(new DateTimeType(date));
        return a;
    }

    private MedicationStatement medicationStatementByReference(Reference p, String date) {
        Medication med = new Medication();
        med.getCode().addCoding().setSystem("http://www.whocc.no/atc").setCode("C08CA01");
        Reference medRef = create(med);
        MedicationStatement ms = new MedicationStatement();
        ms.setStatus(MedicationStatement.MedicationStatementStatus.ACTIVE);
        ms.setSubject(p);
        ms.setMedication(medRef);
        ms.setEffective(new DateTimeType(date));
        return ms;
    }

    private Procedure procedure(Reference p, String code, String date) {
        Procedure pr = new Procedure();
        pr.setStatus(Procedure.ProcedureStatus.COMPLETED);
        pr.setSubject(p);
        pr.getCode().addCoding().setSystem(PROC).setCode(code);
        pr.setPerformed(new DateTimeType(date));
        return pr;
    }
}
