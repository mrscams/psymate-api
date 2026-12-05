package com.psymate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.psymate.overview.OverviewSupport;
import com.psymate.testsupport.SharedPostgres;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * G Q112 : trois types de liens ({@code caused_by}, {@code follows}, {@code part_of}) sont retirés
 * de la saisie par V19, sans qu'aucun lien existant soit converti ni supprimé. Un lien ancien de
 * ces types reste lu partout (liens d'une entrée, graphe, vue d'ensemble, export du dossier) avec
 * son libellé d'origine et son sens ; l'API refuse seulement d'en créer.
 *
 * <p>Les entrées sont créées par l'API ; les liens de types retirés sont posés en SQL, puisque
 * l'API les refuse, en ajustant {@code entry.link_count} et {@code patient.clinical_rev} comme le
 * fait le service d'écriture. PostgreSQL réel (Testcontainers), horloge fixée.
 */
@Import(SharedPostgres.class)
class RetiredLinkTypesIT extends OverviewSupport {

  private UUID situation;
  private UUID event;
  private UUID feeling;
  private UUID note;

  @BeforeEach
  void entries() throws Exception {
    situation = situation("Conflit au travail", daysAgo(20));
    Map<String, Object> eventPayload = base("event", daysAgo(6));
    eventPayload.put("title", "Entretien annuel");
    event = post(eventPayload);
    // Ressenti antérieur à l'événement : seul un lien peut « commenter » l'événement.
    Map<String, Object> feelingPayload = base("feeling", daysAgo(8));
    feelingPayload.put("body", "Boule au ventre");
    feelingPayload.put("feeling", Map.of("emotionCode", "anxiety", "intensity", 7));
    feeling = post(feelingPayload);
    note = note("Note de suivi", daysAgo(7));
  }

  // ---- données : liens anciens

  /** Lien accepté d'un type retiré, tel qu'il a été posé avant V19. */
  private UUID oldLink(UUID source, UUID target, String type) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into link (id, tenant_id, patient_id, source_id, target_id, link_type, directed,"
            + " provenance, status, author_id) values (?, ?, ?, ?, ?, ?, true, 'manual',"
            + " 'accepted', ?)",
        id,
        tenant,
        patient,
        source,
        target,
        type,
        me);
    jdbc.update("update entry set link_count = link_count + 1 where id in (?, ?)", source, target);
    touchRev();
    return id;
  }

  /**
   * Le ressenti est causé par l'événement, fait partie de la situation ; la note suit l'événement.
   */
  private void oldLinks() {
    oldLink(feeling, event, "caused_by");
    oldLink(note, event, "follows");
    oldLink(feeling, situation, "part_of");
  }

  // ---- requêtes

  private DocumentContext linksOf(UUID entry, String language) throws Exception {
    return JsonPath.parse(
        body(
            mvc.perform(
                    MockMvcRequestBuilders.get("/api/entries/{id}/links", entry)
                        .header("Accept-Language", language)
                        .with(auth))
                .andExpect(status().isOk())));
  }

  private static String field(DocumentContext links, String linkType, String field) {
    List<String> values = links.read("$[?(@.linkType == '" + linkType + "')]." + field);
    assertThat(values).as(linkType + "." + field).hasSize(1);
    return values.get(0);
  }

  private DocumentContext graph(String query) throws Exception {
    return JsonPath.parse(
        body(
            mvc.perform(
                    MockMvcRequestBuilders.get("/api/patients/" + patient + "/graph" + query)
                        .with(auth))
                .andExpect(status().isOk())));
  }

  private static Map<String, Object> edge(DocumentContext graph, String linkType) {
    List<Map<String, Object>> edges = graph.read("$.edges[?(@.linkType == '" + linkType + "')]");
    assertThat(edges).as("arête " + linkType).hasSize(1);
    return edges.get(0);
  }

  private String exportMarkdown() throws Exception {
    return mvc.perform(
            MockMvcRequestBuilders.get("/api/patients/{id}/export", patient)
                .queryParam("format", "md")
                .with(auth))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
  }

  private ResultActions createLink(UUID from, UUID to, String linkType) throws Exception {
    return send(
        MockMvcRequestBuilders.post("/api/entries/{id}/links", from),
        Map.of("targetId", to.toString(), "linkType", linkType));
  }

  // ---- (a) lecture : liens d'une entrée

  @Test
  void linksOfAnEntryKeepTheirOriginalLabelAndDirectionInFrench() throws Exception {
    oldLinks();

    DocumentContext ofFeeling = linksOf(feeling, "fr");
    assertThat(ofFeeling.read("$.length()", Integer.class)).isEqualTo(2);
    assertThat(field(ofFeeling, "caused_by", "label")).isEqualTo("est causé par");
    assertThat(field(ofFeeling, "caused_by", "sentence"))
        .isEqualTo("Boule au ventre est causé par Entretien annuel");
    assertThat(field(ofFeeling, "caused_by", "sourceId")).isEqualTo(feeling.toString());
    assertThat(field(ofFeeling, "caused_by", "targetId")).isEqualTo(event.toString());
    assertThat(field(ofFeeling, "caused_by", "status")).isEqualTo("accepted");
    assertThat(field(ofFeeling, "part_of", "label")).isEqualTo("fait partie de");
    assertThat(field(ofFeeling, "part_of", "sentence"))
        .isEqualTo("Boule au ventre fait partie de Conflit au travail");

    // Vu depuis la cible : le libellé inverse du type retiré.
    DocumentContext ofEvent = linksOf(event, "fr");
    assertThat(ofEvent.read("$.length()", Integer.class)).isEqualTo(2);
    assertThat(field(ofEvent, "caused_by", "label")).isEqualTo("cause");
    assertThat(field(ofEvent, "caused_by", "sentence"))
        .isEqualTo("Entretien annuel cause Boule au ventre");
    assertThat(field(ofEvent, "follows", "label")).isEqualTo("suivi de");
    assertThat(field(linksOf(note, "fr"), "follows", "label")).isEqualTo("fait suite à");
    assertThat(field(linksOf(situation, "fr"), "part_of", "label")).isEqualTo("comprend");
  }

  @Test
  void linksOfAnEntryKeepTheirLabelInEnglishAndArabic() throws Exception {
    oldLinks();

    DocumentContext english = linksOf(feeling, "en");
    assertThat(field(english, "caused_by", "label")).isEqualTo("is caused by");
    assertThat(field(english, "part_of", "label")).isEqualTo("is part of");
    assertThat(field(linksOf(event, "en"), "caused_by", "label")).isEqualTo("causes");
    assertThat(field(linksOf(event, "en"), "follows", "label")).isEqualTo("followed by");

    // Libellés arabes de V17, inchangés par V19.
    DocumentContext arabic = linksOf(feeling, "ar");
    assertThat(field(arabic, "caused_by", "label")).isEqualTo("ناتج عن");
    assertThat(field(arabic, "part_of", "label")).isEqualTo("جزء من");
    assertThat(field(linksOf(event, "ar"), "caused_by", "label")).isEqualTo("يُسبِّب");
    assertThat(field(linksOf(note, "ar"), "follows", "label")).isEqualTo("يلي");
  }

  // ---- (a) lecture : graphe

  @Test
  void theGraphStillRendersEdgesOfRetiredTypesWithTheirDirection() throws Exception {
    UUID causedBy = oldLink(feeling, event, "caused_by");
    oldLink(note, event, "follows");
    oldLink(feeling, situation, "part_of");

    DocumentContext whole = graph("");
    assertThat(whole.read("$.edges.length()", Integer.class)).isEqualTo(3);
    assertThat(whole.read("$.nodes.length()", Integer.class)).isEqualTo(4);
    Map<String, Object> edge = edge(whole, "caused_by");
    assertThat(edge)
        .containsEntry("id", causedBy.toString())
        .containsEntry("source", feeling.toString())
        .containsEntry("target", event.toString())
        .containsEntry("directed", true)
        .containsEntry("status", "accepted");
    assertThat(edge(whole, "part_of")).containsEntry("target", situation.toString());

    // Voisinage d'une racine : les liens anciens sont suivis comme les autres.
    DocumentContext around = graph("?root=" + situation + "&depth=3");
    assertThat(around.read("$.nodes.length()", Integer.class)).isEqualTo(4);
    assertThat(around.read("$.edges[*].linkType", List.class))
        .containsExactlyInAnyOrder("caused_by", "follows", "part_of");
  }

  @Test
  void theGraphFilterAcceptsARetiredTypeAndStillRefusesAnUnknownOne() throws Exception {
    oldLinks();
    createLink(situation, feeling, "triggers").andExpect(status().isCreated());

    DocumentContext follows = graph("?root=" + event + "&linkTypes=follows");
    assertThat(follows.read("$.edges[*].linkType", List.class)).containsExactly("follows");
    assertThat(follows.read("$.nodes[*].id", List.class))
        .containsExactlyInAnyOrder(event.toString(), note.toString());

    DocumentContext mixed = graph("?linkTypes=part_of,triggers");
    assertThat(mixed.read("$.edges[*].linkType", List.class))
        .containsExactlyInAnyOrder("part_of", "triggers");

    mvc.perform(
            MockMvcRequestBuilders.get("/api/patients/{id}/graph", patient)
                .queryParam("linkTypes", "nope")
                .with(auth))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.errors[0].field").value("linkTypes"))
        .andExpect(jsonPath("$.errors[0].code").value("INVALID_VALUE"));
  }

  // ---- (a) lecture : vue d'ensemble

  @Test
  void theOverviewCountsOldLinksInItsProjectionAndItsNarrative() throws Exception {
    DocumentContext before = overview();
    assertThat(String.join(" ", before.read("$.narrative.sentences", List.class)))
        .contains("Entretien annuel")
        .contains("pas encore été commenté");
    assertThat(before.read("$.activeSituations[0].linkCount", Integer.class)).isZero();
    assertThat(before.read("$.activeSituations[0].linkedFeelingCount", Integer.class)).isZero();

    oldLinks();

    DocumentContext after = overview();
    // Récit : le lien caused_by commente l'événement, comme tout lien accepté.
    assertThat(String.join(" ", after.read("$.narrative.sentences", List.class)))
        .doesNotContain("pas encore été commenté");
    // Projection : le lien part_of rattache le ressenti à la situation active.
    assertThat(after.read("$.activeSituations[0].entryId", String.class))
        .isEqualTo(situation.toString());
    assertThat(after.read("$.activeSituations[0].linkCount", Integer.class)).isEqualTo(1);
    assertThat(after.read("$.activeSituations[0].linkedFeelingCount", Integer.class)).isEqualTo(1);
    assertThat(after.read("$.activeSituations[0].averageIntensity", Double.class)).isEqualTo(7.0);
  }

  // ---- (a) lecture : export du dossier

  @Test
  void thePatientExportWritesOldLinksWithTheirLabelOnBothSides() throws Exception {
    oldLinks();

    String md = exportMarkdown();

    assertThat(md).contains("est causé par : Entretien annuel");
    assertThat(md).contains("cause : Boule au ventre");
    assertThat(md).contains("fait suite à : Entretien annuel");
    assertThat(md).contains("suivi de : Note de suivi");
    assertThat(md).contains("fait partie de : Conflit au travail");
    assertThat(md).contains("comprend : Boule au ventre");
  }

  // ---- (b) écriture refusée

  @ParameterizedTest
  @ValueSource(strings = {"caused_by", "follows", "part_of"})
  void creatingALinkOfARetiredTypeIsRefusedAsAnUnknownType(String retired) throws Exception {
    // Couples que la matrice de chaque type admettait avant V19.
    UUID source = "follows".equals(retired) ? note : feeling;
    UUID target = "part_of".equals(retired) ? situation : event;

    createLink(source, target, retired)
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("UNKNOWN_LINK_TYPE"))
        .andExpect(jsonPath("$.errors[0].field").value("linkType"))
        .andExpect(jsonPath("$.errors[0].code").value("UNKNOWN_LINK_TYPE"));

    assertThat(count("select count(*) from link where patient_id = ?", patient)).isZero();
    assertThat(count("select link_count from entry where id = ?", source)).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"caused_by", "follows", "part_of"})
  void creatingAnEntryWithALinkOfARetiredTypeIsRefusedAndCreatesNothing(String retired)
      throws Exception {
    int entriesBefore = count("select count(*) from entry where patient_id = ?", patient);
    Map<String, Object> payload = base("note", daysAgo(1));
    payload.put("body", "Note refusée");
    payload.put("sessionId", session.toString());
    payload.put(
        "links",
        List.of(
            Map.of(
                "targetId", situation.toString(), "linkType", retired, "direction", "outgoing")));

    send(MockMvcRequestBuilders.post("/api/patients/{id}/entries", patient), payload)
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.errors[0].field").value("links[0].linkType"))
        .andExpect(jsonPath("$.errors[0].code").value("UNKNOWN_LINK_TYPE"));

    assertThat(count("select count(*) from entry where patient_id = ?", patient))
        .isEqualTo(entriesBefore);
    assertThat(count("select count(*) from link where patient_id = ?", patient)).isZero();
  }

  @Test
  void changingALinkToARetiredTypeIsRefusedAndLeavesItUntouched() throws Exception {
    String linkId = id(createLink(situation, feeling, "triggers").andExpect(status().isCreated()));

    send(MockMvcRequestBuilders.patch("/api/links/{id}", linkId), Map.of("linkType", "caused_by"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("UNKNOWN_LINK_TYPE"));

    assertThat(
            jdbc.queryForObject(
                "select link_type || ':' || status from link where id = ?",
                String.class,
                UUID.fromString(linkId)))
        .isEqualTo("triggers:accepted");
  }

  // ---- les autres opérations sur un lien ancien continuent de marcher

  @Test
  void anOldLinkCanBeChangedToAnActiveType() throws Exception {
    UUID old = oldLink(feeling, event, "caused_by");

    String replacement =
        id(
            send(
                    MockMvcRequestBuilders.patch("/api/links/{id}", old),
                    Map.of("linkType", "co_occurs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linkType").value("co_occurs"))
                .andExpect(jsonPath("$.label").value("lié à"))
                .andExpect(jsonPath("$.sourceId").value(feeling.toString()))
                .andExpect(jsonPath("$.targetId").value(event.toString())));

    // L'ancien lien n'est ni réécrit ni supprimé : il est remplacé, comme tout changement de type.
    assertThat(
            jdbc.queryForObject(
                "select link_type || ':' || status || ':' || superseded_by from link where id = ?",
                String.class,
                old))
        .isEqualTo("caused_by:superseded:" + replacement);
    assertThat(count("select link_count from entry where id = ?", feeling)).isEqualTo(1);
  }

  @Test
  void anOldLinkCanBeRemovedAndIsKeptAsSuperseded() throws Exception {
    UUID old = oldLink(feeling, situation, "part_of");

    send(MockMvcRequestBuilders.delete("/api/links/{id}", old), null)
        .andExpect(status().isNoContent());

    assertThat(
            jdbc.queryForObject(
                "select link_type || ':' || status from link where id = ?", String.class, old))
        .isEqualTo("part_of:superseded");
    assertThat(count("select link_count from entry where id = ?", feeling)).isZero();
    assertThat(count("select link_count from entry where id = ?", situation)).isZero();
    assertThat(linksOf(feeling, "fr").read("$.length()", Integer.class)).isZero();
  }

  @Test
  void archivingAnEntrySupersedesItsOldLinksToo() throws Exception {
    UUID old = oldLink(note, event, "follows");

    archive(note);

    await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(200))
        .untilAsserted(
            () ->
                assertThat(
                        jdbc.queryForObject(
                            "select status from link where id = ?", String.class, old))
                    .isEqualTo("superseded"));
    assertThat(count("select link_count from entry where id = ?", event)).isZero();
  }
}
