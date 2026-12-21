package ca.uhn.fhir.jpa.starter.operator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.AllergyIntolerance;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Composition;
import org.hl7.fhir.r4.model.Condition;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.DiagnosticReport;
import org.hl7.fhir.r4.model.DocumentReference;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Immunization;
import org.hl7.fhir.r4.model.MedicationDispense;
import org.hl7.fhir.r4.model.MedicationStatement;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Procedure;
import org.hl7.fhir.r4.model.Resource;
import org.hl7.fhir.r4.model.StringType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.dao.ISearchBuilder;
import ca.uhn.fhir.jpa.dao.SearchBuilderFactory;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.model.dao.JpaPid;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.annotation.Operation;
import ca.uhn.fhir.rest.annotation.OperationParam;
import ca.uhn.fhir.rest.api.SortOrderEnum;
import ca.uhn.fhir.rest.api.SortSpec;
import ca.uhn.fhir.rest.api.server.IBundleProvider;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.param.DateParam;
import ca.uhn.fhir.rest.param.DateRangeParam;
import ca.uhn.fhir.rest.param.ReferenceOrListParam;
import ca.uhn.fhir.rest.param.ReferenceParam;
import ca.uhn.fhir.rest.param.TokenParam;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;

@Component
public class DatiCliniciDisponibiliProvider {

    private static final List<String> SUPPORTED_RESOURCE_TYPES = List.of(
            "Observation",
            "Condition",
            "AllergyIntolerance",
            "MedicationStatement",
            "MedicationDispense",
            "Immunization",
            "Procedure",
            "DiagnosticReport");

    @Autowired
    private IFhirResourceDao<Observation> observationDao;

    @Autowired
    private IFhirResourceDao<Condition> conditionDao;

    @Autowired
    private IFhirResourceDao<AllergyIntolerance> allergyIntoleranceDao;

    @Autowired
    private IFhirResourceDao<MedicationStatement> medicationStatementDao;

    @Autowired
    private IFhirResourceDao<MedicationDispense> medicationDispenseDao;

    @Autowired
    private IFhirResourceDao<Immunization> immunizationDao;

    @Autowired
    private IFhirResourceDao<Procedure> procedureDao;

    @Autowired
    private IFhirResourceDao<DiagnosticReport> diagnosticReportDao;

    @Autowired
    private IFhirResourceDao<Patient> patientDao;

    @Autowired
    private IFhirResourceDao<Composition> compositionDao;

    @Autowired
    private IFhirResourceDao<DocumentReference> documentReferenceDao;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private IHapiTransactionService transactionService;

    @SuppressWarnings("rawtypes")
    @Autowired
    private SearchBuilderFactory searchBuilderFactory;

    private static final Logger log = LoggerFactory.getLogger(DatiCliniciDisponibiliProvider.class);

    @Operation(name = "$dati-clinici-disponibili", idempotent = true)
    public Bundle datiCliniciDisponibili(
            @OperationParam(name = "patientValue", min = 1) StringType patientValue,
            @OperationParam(name = "dateFrom", min = 0) DateType dateFrom,
            @OperationParam(name = "dateTo", min = 0) DateType dateTo,
            @OperationParam(name = "resourceType", min = 0) StringType resourceType,
            RequestDetails requestDetails) {

        // *************************************
        // Check on resourceType
        if (resourceType != null && !resourceType.isEmpty()) {
            String rt = resourceType.getValue();
            if (!SUPPORTED_RESOURCE_TYPES.contains(rt)) {
                throw new InvalidRequestException(
                        "resourceType non supportato: '" + rt + "'. Valori ammessi: "
                                + String.join(", ", SUPPORTED_RESOURCE_TYPES));
            }
        }

        // **************************************
        // Search PATIENT
        String patientValueStr = patientValue.getValue();
        SearchParameterMap patientSearch = new SearchParameterMap();
        patientSearch.setLoadSynchronous(true);
        patientSearch.add(Patient.SP_IDENTIFIER, new TokenParam(null, patientValueStr));
        IBundleProvider patientResults = patientDao.search(patientSearch, requestDetails);

        List<Patient> patients = patientResults.getResources(0, Integer.MAX_VALUE)
                .stream()
                .filter(r -> r instanceof Patient)
                .map(r -> (Patient) r)
                .toList();

        if (patients.isEmpty()) {
            throw new InvalidRequestException(
                    "Nessun Patient trovato con identifier: " + patientValueStr);
        }

        IIdType patientId = patients.get(0).getIdElement().toUnqualifiedVersionless();

        // ********************************
        // DATE RANGE
        DateRangeParam dateRange = null;
        if (dateFrom != null || dateTo != null) {
            dateRange = new DateRangeParam();
            if (dateFrom != null) {
                dateRange.setLowerBound(new DateParam("ge" + dateFrom.getValueAsString()));
            }
            if (dateTo != null) {
                dateRange.setUpperBound(new DateParam("le" + dateTo.getValueAsString()));
            }
        }

        List<String> resourcesToSearch = (resourceType != null && !resourceType.isEmpty())
                ? List.of(resourceType.getValue())
                : SUPPORTED_RESOURCE_TYPES;

        Bundle bundle = new Bundle();
        bundle.setType(Bundle.BundleType.SEARCHSET);

        Set<String> addedResourceKeys = new LinkedHashSet<>();
        Set<String> addedCodeKeys = new LinkedHashSet<>();

        for (String rt : resourcesToSearch) {
            long t0 = System.nanoTime();

            // 1-2. Stessa selezione di prima (prima risorsa per codice nell'ordine _lastUpdated DESC,
            //      sempre quelle senza codice), calcolata da id e indice dei codici: si caricano per intero
            //      solo le risorse selezionate, non tutte quelle del paziente.
            SelectionResult selection = selectByIndex(rt, patientId, dateRange, requestDetails, addedCodeKeys);
            List<Resource> selected = selection.selected();
            long tRead = System.nanoTime();

            // 3. Documenti (Composition e DocumentReference) solo delle risorse selezionate che producono
            //    una voce nella List del Query (con un codice). Sono gli stessi che il _revinclude aggiungeva
            //    per loro; quelli delle risorse scartate o senza codice non cambiano la List finale: il Query
            //    esclude Composition/DocumentReference e le risorse senza codice.
            List<Resource> withCode = selected.stream()
                    .filter(r -> producesListEntry(extractCodeFromResource(r)))
                    .toList();
            Map<String, List<Resource>> documentsByResource = fetchDocuments(withCode, requestDetails);

            // 4. Stesso ordine di prima nel Bundle: per ogni risorsa selezionata la risorsa "light",
            //    poi i suoi documenti (prima le Composition, poi le DocumentReference)
            for (Resource resource : selected) {
                CodeableConcept codeConcept = extractCodeFromResource(resource);
                addToBundle(bundle, toLightResource(resource, codeConcept), Bundle.SearchEntryMode.MATCH,
                        addedResourceKeys);
                for (Resource doc : documentsByResource.getOrDefault(resourceKey(resource), List.of())) {
                    addToBundle(bundle, doc, Bundle.SearchEntryMode.INCLUDE, addedResourceKeys);
                }
            }

            long tEnd = System.nanoTime();
            log.info("[dati-clinici-disponibili] tipo={} risorse={} selezionate={} (con codice {}, lette per intero {}) "
                    + "in {} ms (selezione {} ms, documenti {} ms)",
                    rt, selection.total(), selected.size(), withCode.size(), selection.loaded(),
                    (tEnd - t0) / 1_000_000, (tRead - t0) / 1_000_000, (tEnd - tRead) / 1_000_000);
        }

        int matchCount = (int) bundle.getEntry().stream()
                .filter(e -> e.getSearch().getMode() == Bundle.SearchEntryMode.MATCH)
                .count();
        bundle.setTotal(matchCount);

        return bundle;
    }

    /** Riferimenti per query nella ricerca raggruppata dei documenti (Composition?entry=a,b,c). */
    private static final int DOCUMENT_BATCH_SIZE = 50;

    /** Massimo di id letti per tipo (il default HAPI per le ricerche interne e' 10.000). */
    private static final int MAX_IDS_PER_TYPE = 1_000_000;

    /** Id per query nella lettura dei codici dall'indice (clausola IN). */
    private static final int INDEX_BATCH_SIZE = 900;

    /** Search parameter di tipo token che indicizza il codice usato da {@link #extractCodeFromResource}. */
    private static final Map<String, String> CODE_SEARCH_PARAM = Map.of(
            "Observation", "code",
            "Condition", "code",
            "AllergyIntolerance", "code",
            "MedicationStatement", "code",
            "MedicationDispense", "code",
            "Immunization", "vaccine-code",
            "Procedure", "code",
            "DiagnosticReport", "code");

    /** Esito della selezione per un tipo di risorsa. */
    private record SelectionResult(List<Resource> selected, int total, int loaded) {
    }

    /**
     * Seleziona le risorse del tipo con la stessa regola della versione originale (ordine _lastUpdated DESC,
     * prima risorsa per chiave di codice, sempre quelle senza chiave) senza caricare tutte le risorse:
     * <ol>
     * <li>id interni (PID) delle risorse del tipo per il Patient e il periodo, nell'ordine _lastUpdated DESC
     * (una query, nessuna risorsa caricata);</li>
     * <li>system|code di ciascuna risorsa dalla tabella di indice HFJ_SPIDX_TOKEN, per il search parameter
     * di codice del tipo (query a blocchi);</li>
     * <li>stessa chiave di {@link #getCodeKey}: la prima risorsa per chiave viene selezionata. Le risorse
     * senza codice indicizzato (nessun coding con system o code) vengono sempre selezionate, come prima;</li>
     * <li>caricamento per intero solo delle risorse selezionate.</li>
     * </ol>
     * Dopo il caricamento la chiave viene ricalcolata dalla risorsa con {@link #getCodeKey}: se per un caso
     * particolare (es. codice indicizzato da un path diverso, testo senza coding) l'indice non bastasse, si
     * ripiega sulla lettura completa del tipo come nella versione precedente, cosi' il risultato resta
     * comunque identico.
     */
    private SelectionResult selectByIndex(String rt, IIdType patientId, DateRangeParam dateRange,
            RequestDetails requestDetails, Set<String> addedCodeKeys) {

        IFhirResourceDao<?> dao = getDaoForResourceType(rt);
        SearchParameterMap map = buildBaseMap(getPatientSPForResourceType(rt), patientId,
                getDateSPForResourceType(rt), dateRange);
        map.setLoadSynchronous(true);
        map.setLoadSynchronousUpTo(MAX_IDS_PER_TYPE);
        map.setSort(new SortSpec("_lastUpdated", SortOrderEnum.DESC));

        List<JpaPid> pids = dao.searchForIds(map, requestDetails);
        if (pids.isEmpty()) {
            return new SelectionResult(List.of(), 0, 0);
        }
        if (pids.size() >= MAX_IDS_PER_TYPE) {
            log.warn("[dati-clinici-disponibili] tipo={} raggiunto il limite di {} risorse: lettura completa", rt,
                    MAX_IDS_PER_TYPE);
            return selectByFullRead(rt, patientId, dateRange, requestDetails, addedCodeKeys);
        }

        Map<Long, TreeSet<String>> codesByPid = loadIndexedCodes(rt, pids);

        // Risorse per cui l'indice non basta a ricostruire la chiave: senza token di codice (la chiave puo'
        // venire dal testo) e, per AllergyIntolerance, tutte (il search parameter "code" indicizza anche
        // reaction.substance, mentre la chiave usa solo AllergyIntolerance.code). Per queste la chiave si
        // calcola dalla risorsa, caricandola: sono le risorse senza codice, quindi in genere poche.
        boolean indexAlwaysReliable = !"AllergyIntolerance".equals(rt);
        List<JpaPid> needResource = pids.stream()
                .filter(p -> !indexAlwaysReliable || !codesByPid.containsKey(p.getId()))
                .toList();
        Map<Long, Resource> preloaded = new HashMap<>();
        List<Resource> preloadedList = loadByPids(dao, needResource, requestDetails);
        for (int i = 0; i < preloadedList.size(); i++) {
            preloaded.put(needResource.get(i).getId(), preloadedList.get(i));
        }

        // Selezione, senza toccare addedCodeKeys finche' la verifica non e' riuscita
        Set<String> seen = new LinkedHashSet<>(addedCodeKeys);
        List<JpaPid> chosen = new ArrayList<>();
        Map<Long, String> expectedKey = new LinkedHashMap<>();
        for (JpaPid pid : pids) {
            Resource pre = preloaded.get(pid.getId());
            String key;
            if (pre != null) {
                key = getCodeKey(rt, extractCodeFromResource(pre));
            } else {
                key = rt + ":" + String.join(",", codesByPid.get(pid.getId()));
            }
            if (key != null && !seen.add(key)) {
                continue;
            }
            chosen.add(pid);
            expectedKey.put(pid.getId(), key);
        }

        List<JpaPid> toLoad = chosen.stream().filter(p -> !preloaded.containsKey(p.getId())).toList();
        Map<Long, Resource> loadedById = new HashMap<>(preloaded);
        List<Resource> loadedList = loadByPids(dao, toLoad, requestDetails);
        for (int i = 0; i < loadedList.size(); i++) {
            loadedById.put(toLoad.get(i).getId(), loadedList.get(i));
        }
        List<Resource> loaded = new ArrayList<>(chosen.size());
        for (JpaPid pid : chosen) {
            loaded.add(loadedById.get(pid.getId()));
        }

        // Verifica: la chiave calcolata dalla risorsa deve coincidere con quella dell'indice
        for (int i = 0; i < loaded.size(); i++) {
            Resource r = loaded.get(i);
            String fromResource = getCodeKey(rt, extractCodeFromResource(r));
            String fromIndex = expectedKey.get(chosen.get(i).getId());
            if (!java.util.Objects.equals(fromResource, fromIndex)) {
                log.warn("[dati-clinici-disponibili] tipo={} chiave da indice '{}' diversa da risorsa '{}' ({}): "
                        + "lettura completa", rt, fromIndex, fromResource, resourceKey(r));
                return selectByFullRead(rt, patientId, dateRange, requestDetails, addedCodeKeys);
            }
        }
        addedCodeKeys.clear();
        addedCodeKeys.addAll(seen);
        return new SelectionResult(loaded, pids.size(), loadedById.size());
    }

    /**
     * system|code indicizzati (search parameter di codice del tipo) per ciascun PID, letti da HFJ_SPIDX_TOKEN.
     * Stesso formato della chiave di {@link #getCodeKey}: "system|code", system/code mancanti come stringa vuota.
     */
    private Map<Long, TreeSet<String>> loadIndexedCodes(String rt, List<JpaPid> pids) {
        String paramName = CODE_SEARCH_PARAM.get(rt);
        Map<Long, TreeSet<String>> out = new HashMap<>();
        for (int from = 0; from < pids.size(); from += INDEX_BATCH_SIZE) {
            List<Long> chunk = pids.subList(from, Math.min(pids.size(), from + INDEX_BATCH_SIZE)).stream()
                    .map(JpaPid::getId).toList();
            List<Object[]> rows = transactionService.withSystemRequest().execute(() -> entityManager
                    .createQuery("SELECT t.myResourcePid, t.mySystem, t.myValue FROM ResourceIndexedSearchParamToken t"
                            + " WHERE t.myResourcePid IN (:pids) AND t.myResourceType = :rt AND t.myParamName = :sp",
                            Object[].class)
                    .setParameter("pids", chunk)
                    .setParameter("rt", rt)
                    .setParameter("sp", paramName)
                    .getResultList());
            for (Object[] row : rows) {
                String system = row[1] == null ? "" : (String) row[1];
                String value = row[2] == null ? "" : (String) row[2];
                if (system.isEmpty() && value.isEmpty()) {
                    continue;
                }
                out.computeIfAbsent((Long) row[0], k -> new TreeSet<>()).add(system + "|" + value);
            }
        }
        return out;
    }

    /** PID per blocco nel caricamento massivo delle risorse. */
    private static final int LOAD_BATCH_SIZE = 500;

    /**
     * Carica le risorse per PID: stessa dimensione e stesso ordine della lista richiesta.
     * Usa il caricamento massivo di HAPI (una query per blocco, risorse rimesse nella posizione richiesta)
     * invece di una lettura per risorsa: con migliaia di risorse senza codice (es. AllergyIntolerance con la
     * sola reaction.substance) le letture singole erano decine di migliaia di query.
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private List<Resource> loadByPids(IFhirResourceDao<?> dao, List<JpaPid> pids, RequestDetails requestDetails) {
        List<Resource> out = new ArrayList<>(pids.size());
        if (pids.isEmpty()) {
            return out;
        }
        ISearchBuilder builder = searchBuilderFactory.newSearchBuilder(dao.getResourceType().getSimpleName(),
                dao.getResourceType());
        transactionService.withRequest(requestDetails).execute(() -> {
            for (int from = 0; from < pids.size(); from += LOAD_BATCH_SIZE) {
                List<JpaPid> chunk = pids.subList(from, Math.min(pids.size(), from + LOAD_BATCH_SIZE));
                List<IBaseResource> loaded = new ArrayList<>(chunk.size());
                builder.loadResourcesByPid(chunk, List.of(), loaded, false, requestDetails);
                for (IBaseResource r : loaded) {
                    out.add((Resource) r);
                }
            }
            return null;
        });
        if (out.size() != pids.size() || out.contains(null)) {
            throw new IllegalStateException("Caricamento massivo incompleto: richieste " + pids.size()
                    + " risorse, caricate " + out.stream().filter(java.util.Objects::nonNull).count());
        }
        return out;
    }

    /**
     * Selezione con lettura completa delle risorse del tipo (comportamento della versione precedente), usata
     * solo come ripiego se l'indice non permette di garantire lo stesso risultato.
     */
    private SelectionResult selectByFullRead(String rt, IIdType patientId, DateRangeParam dateRange,
            RequestDetails requestDetails, Set<String> addedCodeKeys) {
        List<Resource> all = searchPrimaryResources(rt, patientId, dateRange, requestDetails);
        List<Resource> selected = new ArrayList<>();
        for (Resource resource : all) {
            String codeKey = getCodeKey(rt, extractCodeFromResource(resource));
            if (codeKey != null && !addedCodeKeys.add(codeKey)) {
                continue;
            }
            selected.add(resource);
        }
        return new SelectionResult(selected, all.size(), all.size());
    }

    /**
     * Tutte le risorse del tipo per il Patient (e il periodo), nello stesso ordine della versione
     * precedente (_lastUpdated DESC), senza _revinclude e con una sola query.
     */
    private List<Resource> searchPrimaryResources(
            String resourceTypeName,
            IIdType patientId,
            DateRangeParam dateRange,
            RequestDetails requestDetails) {

        IFhirResourceDao<?> dao = getDaoForResourceType(resourceTypeName);
        SearchParameterMap map = buildBaseMap(
                getPatientSPForResourceType(resourceTypeName),
                patientId,
                getDateSPForResourceType(resourceTypeName),
                dateRange);
        map.setLoadSynchronous(true);
        map.setSort(new SortSpec("_lastUpdated", SortOrderEnum.DESC));

        List<Resource> collected = new ArrayList<>();
        for (IBaseResource r : dao.searchForResources(map, requestDetails)) {
            if (r instanceof Resource res && res.getResourceType().name().equals(resourceTypeName)) {
                collected.add(res);
            }
        }
        return collected;
    }

    /**
     * Vero se la risorsa produce una voce nella List finale del Query
     * (FHIRSRV.createDatiCliniciDisponibili: primo coding con code valorizzato).
     */
    private static boolean producesListEntry(CodeableConcept codeConcept) {
        return codeConcept != null && codeConcept.hasCoding() && codeConcept.getCodingFirstRep().hasCode();
    }

    /**
     * Documenti delle risorse selezionate, come li aggiungevano i _revinclude della versione precedente:
     * Composition con section.entry che referenzia la risorsa (Composition:entry) e DocumentReference
     * con context.related che referenzia la risorsa o una di quelle Composition
     * (DocumentReference:related con iterate). Ricerche raggruppate: poche query per tipo di risorsa.
     *
     * @return per ogni risorsa (chiave Tipo/id) le sue Composition seguite dalle sue DocumentReference
     */
    private Map<String, List<Resource>> fetchDocuments(List<Resource> resources, RequestDetails requestDetails) {
        Map<String, List<Resource>> byResource = new LinkedHashMap<>();
        if (resources.isEmpty()) {
            return byResource;
        }
        List<String> resourceRefs = resources.stream().map(this::resourceKey).toList();
        resourceRefs.forEach(k -> byResource.put(k, new ArrayList<>()));

        // Composition che referenziano le risorse
        Map<String, Set<String>> compositionsOfResource = new LinkedHashMap<>();
        Map<String, Resource> compositions = new LinkedHashMap<>();
        for (Resource comp : searchByReference(compositionDao, Composition.SP_ENTRY, resourceRefs, requestDetails)) {
            String compKey = resourceKey(comp);
            compositions.putIfAbsent(compKey, comp);
            for (String ref : referencesOf(((Composition) comp).getSection())) {
                if (byResource.containsKey(ref)) {
                    compositionsOfResource.computeIfAbsent(ref, k -> new LinkedHashSet<>()).add(compKey);
                }
            }
        }

        // DocumentReference collegate alle risorse o alle loro Composition
        List<String> relatedRefs = new ArrayList<>(resourceRefs);
        relatedRefs.addAll(compositions.keySet());
        List<Resource> docRefs = searchByReference(documentReferenceDao, DocumentReference.SP_RELATED, relatedRefs,
                requestDetails);

        for (String ref : resourceRefs) {
            List<Resource> docs = byResource.get(ref);
            Set<String> compKeys = compositionsOfResource.getOrDefault(ref, Set.of());
            compKeys.forEach(k -> docs.add(compositions.get(k)));
            for (Resource dr : docRefs) {
                Set<String> related = new LinkedHashSet<>();
                ((DocumentReference) dr).getContext().getRelated()
                        .forEach(r -> related.add(normalizeReference(r.getReference())));
                if (related.contains(ref) || related.stream().anyMatch(compKeys::contains)) {
                    docs.add(dr);
                }
            }
        }
        return byResource;
    }

    /** Ricerca {@code <dao>?<param>=ref1,ref2,...} a blocchi, risultati deduplicati per Tipo/id. */
    private List<Resource> searchByReference(IFhirResourceDao<?> dao, String param, List<String> refs,
            RequestDetails requestDetails) {
        Map<String, Resource> found = new LinkedHashMap<>();
        for (int from = 0; from < refs.size(); from += DOCUMENT_BATCH_SIZE) {
            ReferenceOrListParam or = new ReferenceOrListParam();
            refs.subList(from, Math.min(refs.size(), from + DOCUMENT_BATCH_SIZE))
                    .forEach(r -> or.addOr(new ReferenceParam(r)));
            SearchParameterMap map = new SearchParameterMap();
            map.setLoadSynchronous(true);
            map.add(param, or);
            // searchForResources e non search: search applicherebbe il page size di default del server (20)
            // e con piu' di 20 documenti per blocco alcuni andrebbero persi
            for (IBaseResource r : dao.searchForResources(map, requestDetails)) {
                if (r instanceof Resource res) {
                    found.putIfAbsent(resourceKey(res), res);
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    /** Riferimenti (normalizzati a Tipo/id) contenuti nelle section, anche annidate. */
    private Set<String> referencesOf(List<Composition.SectionComponent> sections) {
        Set<String> refs = new LinkedHashSet<>();
        for (Composition.SectionComponent s : sections) {
            s.getEntry().forEach(e -> refs.add(normalizeReference(e.getReference())));
            refs.addAll(referencesOf(s.getSection()));
        }
        return refs;
    }

    /** "http://x/fhir/Observation/1/_history/2" -> "Observation/1". */
    private static String normalizeReference(String reference) {
        if (reference == null) {
            return "";
        }
        IdType id = new IdType(reference);
        return id.hasResourceType() ? id.getResourceType() + "/" + id.getIdPart() : reference;
    }

    private String resourceKey(Resource r) {
        return r.getResourceType().name() + "/" + r.getIdElement().toUnqualifiedVersionless().getIdPart();
    }

    private IFhirResourceDao<?> getDaoForResourceType(String resourceTypeName) {
        return switch (resourceTypeName) {
            case "Observation" -> observationDao;
            case "Condition" -> conditionDao;
            case "AllergyIntolerance" -> allergyIntoleranceDao;
            case "MedicationStatement" -> medicationStatementDao;
            case "MedicationDispense" -> medicationDispenseDao;
            case "Immunization" -> immunizationDao;
            case "Procedure" -> procedureDao;
            case "DiagnosticReport" -> diagnosticReportDao;
            default -> throw new InvalidRequestException(
                    "resourceType non gestito internamente: " + resourceTypeName);
        };
    }

    private String getPatientSPForResourceType(String resourceTypeName) {
        return switch (resourceTypeName) {
            case "Observation" -> Observation.SP_PATIENT;
            case "Condition" -> Condition.SP_PATIENT;
            case "AllergyIntolerance" -> AllergyIntolerance.SP_PATIENT;
            case "MedicationStatement" -> MedicationStatement.SP_PATIENT;
            case "MedicationDispense" -> MedicationDispense.SP_PATIENT;
            case "Immunization" -> Immunization.SP_PATIENT;
            case "Procedure" -> Procedure.SP_PATIENT;
            case "DiagnosticReport" -> DiagnosticReport.SP_PATIENT;
            default -> throw new InvalidRequestException(
                    "resourceType non gestito internamente: " + resourceTypeName);
        };
    }

    private String getDateSPForResourceType(String resourceTypeName) {
        return switch (resourceTypeName) {
            case "Observation" -> Observation.SP_DATE;
            case "Condition" -> Condition.SP_ONSET_DATE;
            case "AllergyIntolerance" -> AllergyIntolerance.SP_DATE;
            case "MedicationStatement" -> MedicationStatement.SP_EFFECTIVE;
            case "MedicationDispense" -> MedicationDispense.SP_WHENHANDEDOVER;
            case "Immunization" -> Immunization.SP_DATE;
            case "Procedure" -> Procedure.SP_DATE;
            case "DiagnosticReport" -> DiagnosticReport.SP_DATE;
            default -> throw new InvalidRequestException(
                    "resourceType non gestito internamente: " + resourceTypeName);
        };
    }

    private SearchParameterMap buildBaseMap(
            String patientSp,
            IIdType patientId,
            String dateSp,
            DateRangeParam dateRange) {

        SearchParameterMap map = new SearchParameterMap();
        map.setLoadSynchronous(true);
        map.add(patientSp, new ReferenceParam(patientId.getValue()));
        if (dateRange != null) {
            map.add(dateSp, dateRange);
        }
        return map;
    }

    private Resource toLightResource(Resource resource, CodeableConcept codeConcept) {
        Resource lightResource = createLightResource(resource);

        if (lightResource != null && resource.hasIdElement()) {
            lightResource.setId(resource.getIdElement().toUnqualifiedVersionless());
        }

        if (lightResource != null && codeConcept != null) {
            setCodeOnLightResource(lightResource, codeConcept);
        }

        return lightResource;
    }

    private String getCodeKey(String resourceTypeName, CodeableConcept codeConcept) {
        if (codeConcept == null) {
            return null;
        }
        if (codeConcept.hasCoding()) {
            List<String> codings = codeConcept.getCoding().stream()
                    .map(c -> (c.hasSystem() ? c.getSystem() : "") + "|" + (c.hasCode() ? c.getCode() : ""))
                    .filter(s -> !s.equals("|"))
                    .sorted()
                    .toList();
            if (!codings.isEmpty()) {
                return resourceTypeName + ":" + String.join(",", codings);
            }
        }
        if (codeConcept.hasText() && !codeConcept.getText().isBlank()) {
            return resourceTypeName + ":text=" + codeConcept.getText().trim();
        }
        return null;
    }

    private Resource createLightResource(Resource resource) {
        String typeName = resource.getResourceType().name();

        return switch (typeName) {
            case "Observation" -> new Observation();
            case "Condition" -> new Condition();
            case "AllergyIntolerance" -> new AllergyIntolerance();
            case "MedicationStatement" -> new MedicationStatement();
            case "MedicationDispense" -> new MedicationDispense();
            case "Immunization" -> new Immunization();
            case "Procedure" -> new Procedure();
            case "DiagnosticReport" -> new DiagnosticReport();
            default -> null;
        };
    }

    private CodeableConcept extractCodeFromResource(Resource resource) {
        String typeName = resource.getResourceType().name();

        return switch (typeName) {
            case "Observation" -> {
                Observation obs = (Observation) resource;
                yield obs.hasCode() ? obs.getCode() : null;
            }
            case "Condition" -> {
                Condition cond = (Condition) resource;
                yield cond.hasCode() ? cond.getCode() : null;
            }
            case "AllergyIntolerance" -> {
                AllergyIntolerance allergy = (AllergyIntolerance) resource;
                yield allergy.hasCode() ? allergy.getCode() : null;
            }
            case "MedicationStatement" -> {
                MedicationStatement ms = (MedicationStatement) resource;
                yield ms.hasMedicationCodeableConcept() ? ms.getMedicationCodeableConcept() : null;
            }
            case "MedicationDispense" -> {
                MedicationDispense md = (MedicationDispense) resource;
                yield md.hasMedicationCodeableConcept() ? md.getMedicationCodeableConcept() : null;
            }
            case "Immunization" -> {
                Immunization imm = (Immunization) resource;
                yield imm.hasVaccineCode() ? imm.getVaccineCode() : null;
            }
            case "Procedure" -> {
                Procedure proc = (Procedure) resource;
                yield proc.hasCode() ? proc.getCode() : null;
            }
            case "DiagnosticReport" -> {
                DiagnosticReport dr = (DiagnosticReport) resource;
                yield dr.hasCode() ? dr.getCode() : null;
            }
            default -> null;
        };
    }

    private void setCodeOnLightResource(Resource lightResource, CodeableConcept code) {
        String typeName = lightResource.getResourceType().name();

        switch (typeName) {
            case "Observation" -> ((Observation) lightResource).setCode(code);
            case "Condition" -> ((Condition) lightResource).setCode(code);
            case "AllergyIntolerance" -> ((AllergyIntolerance) lightResource).setCode(code);
            case "MedicationStatement" -> ((MedicationStatement) lightResource).setMedication(code);
            case "MedicationDispense" -> ((MedicationDispense) lightResource).setMedication(code);
            case "Immunization" -> ((Immunization) lightResource).setVaccineCode(code);
            case "Procedure" -> ((Procedure) lightResource).setCode(code);
            case "DiagnosticReport" -> ((DiagnosticReport) lightResource).setCode(code);
            default -> {
            }
        }
    }

    private void addToBundle(
            Bundle bundle,
            Resource resource,
            Bundle.SearchEntryMode mode,
            Set<String> addedResourceKeys) {

        if (resource == null || !resource.hasIdElement() || resource.getIdElement().isEmpty()) {
            return;
        }

        String key = resource.getResourceType().name() + "/"
                + resource.getIdElement().toUnqualifiedVersionless().getIdPart();

        if (!addedResourceKeys.add(key)) {
            return;
        }

        Bundle.BundleEntryComponent entry = bundle.addEntry();
        entry.setResource(resource);
        entry.setFullUrl(toFullUrl(resource.getIdElement().toUnqualifiedVersionless()));
        entry.getSearch().setMode(mode);
    }

    private String toFullUrl(IIdType id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        if (id.hasBaseUrl()) {
            return id.toUnqualifiedVersionless().getValue();
        }
        return id.getResourceType() + "/" + id.getIdPart();
    }
}