package com.psymate.identity.admin.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.psymate.identity.admin.AbstractAccountsIT;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * G Q110 : un administrateur n'est pas un praticien (A10). Hors de {@code /api/admin/**}, il ne
 * garde que ses routes de compte ; le reste de l'API lui répond 403 PRACTITIONER_ROLE_REQUIRED.
 * Rien ne change pour un praticien ni pour une requête sans session.
 */
class AdminOutsidePractitionerAreaIT extends AbstractAccountsIT {

  /** Une route par module de praticien, plus les pages de compte qui ne concernent que lui. */
  private static final List<String> PRACTITIONER_ROUTES =
      List.of(
          "/api/patients",
          "/api/tags",
          "/api/invoices",
          "/api/payments",
          "/api/billing/summary",
          "/api/agenda/requests",
          "/api/vocabulary/entry-types",
          "/api/me/profile",
          "/api/me/verification",
          "/api/me/professional-info",
          "/api/me/emotions",
          "/api/me/billing-settings",
          "/api/me/billing-services");

  @Test
  void administratorIsRefusedOnEveryPractitionerRoute() throws Exception {
    UUID admin = admin();
    for (String route : PRACTITIONER_ROUTES) {
      MvcResult r = mvc.perform(get(route).with(asAdmin(admin))).andReturn();
      assertThat(status(r)).as(route).isEqualTo(403);
      assertThat(code(r)).as(route).isEqualTo("PRACTITIONER_ROLE_REQUIRED");
    }
    MvcResult r = mvc.perform(get("/api/patients").with(asAdmin(admin))).andReturn();
    assertThat(r.getResponse().getContentType()).startsWith("application/problem+json");
    assertThat(body(r).path("title").asString()).isEqualTo("Accès réservé aux praticiens");
    assertThat(body(r).path("detail").asString())
        .isEqualTo(
            "Cette ressource est réservée aux praticiens ; un compte administrateur n'y a pas"
                + " accès.");
  }

  @Test
  void refusalCoversEveryMethodAndPathVariant() throws Exception {
    UUID admin = admin();
    String id = UUID.randomUUID().toString();
    for (MockHttpServletRequestBuilder request :
        List.of(
            put("/api/me/profile").contentType(MediaType.APPLICATION_JSON).content("{}"),
            patch("/api/patients/" + id).contentType(MediaType.APPLICATION_JSON).content("{}"),
            delete("/api/invoices/" + id),
            post("/api/me/profile/publish"),
            get("/api/patients/" + id + "/overview"),
            get("/api/entries/" + id),
            // Barre finale : hors de la liste des routes de compte, donc fermé.
            get("/api/patients/"),
            get("/api/me/security/"),
            get("/api/me/preferences/"))) {
      MvcResult r = mvc.perform(request.with(asAdmin(admin))).andReturn();
      String route = r.getRequest().getMethod() + " " + r.getRequest().getRequestURI();
      assertThat(status(r)).as(route).isEqualTo(403);
      assertThat(code(r)).as(route).isEqualTo("PRACTITIONER_ROLE_REQUIRED");
    }
  }

  @Test
  void refusalIsServedInTheRequestedLanguage() throws Exception {
    UUID admin = admin();
    MvcResult english =
        mvc.perform(get("/api/patients").with(asAdmin(admin)).header("Accept-Language", "en"))
            .andReturn();
    assertThat(body(english).path("detail").asString())
        .isEqualTo(
            "This resource is restricted to practitioners; an administrator account cannot use"
                + " it.");
    MvcResult arabic =
        mvc.perform(get("/api/patients").with(asAdmin(admin)).header("Accept-Language", "ar"))
            .andReturn();
    assertThat(code(arabic)).isEqualTo("PRACTITIONER_ROLE_REQUIRED");
    assertThat(body(arabic).path("detail").asString()).contains("للممارسين");
  }

  @Test
  void administratorCannotCreateAPatient() throws Exception {
    UUID admin = admin();
    MvcResult r =
        mvc.perform(
                post("/api/patients")
                    .with(asAdmin(admin))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"firstName\":\"Nora\",\"lastName\":\"Test\"}"))
            .andReturn();
    assertThat(status(r)).isEqualTo(403);
    assertThat(code(r)).isEqualTo("PRACTITIONER_ROLE_REQUIRED");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from patient where tenant_id = ?", Integer.class, tenant))
        .isZero();
  }

  @Test
  void administratorKeepsItsAccountRoutesAndTheAdministration() throws Exception {
    UUID admin = admin();
    for (String route :
        List.of("/api/auth/me", "/api/me/security", "/api/me/preferences", "/api/admin/journal")) {
      MvcResult r = mvc.perform(get(route).with(asAdmin(admin))).andReturn();
      assertThat(status(r)).as(route).isEqualTo(200);
    }
    // Écriture de ses préférences d'affichage : traitée par le contrôleur, pas refusée par le rôle.
    MvcResult preferences =
        mvc.perform(
                patch("/api/me/preferences")
                    .with(asAdmin(admin))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}"))
            .andReturn();
    assertThat(status(preferences)).isNotEqualTo(403);
  }

  @Test
  void aPrincipalWithoutAnyAuthorityIsNotAnAdministrator() throws Exception {
    // Beaucoup de tests construisent un praticien sans autorité : la règle refuse le rôle admin,
    // elle n'exige pas un rôle praticien.
    UUID practitioner = practitioner("Dr Sans Autorité", "approved");
    MvcResult r =
        mvc.perform(get("/api/patients").with(as(practitioner, null, "approved"))).andReturn();
    assertThat(status(r)).isEqualTo(200);
  }

  @Test
  void administratorWithoutTwoFactorCanStillEnableIt() throws Exception {
    // Première connexion : la session existe, la 2FA reste à activer. Les routes de compte
    // répondent, l'administration attend la 2FA, l'espace praticien est fermé.
    UUID admin = adminWithoutTwoFactor();
    Cookie session = sessionOf(admin);
    assertThat(status(me(session))).isEqualTo(200);
    assertThat(status(mvc.perform(post("/api/me/2fa/enable").cookie(session)).andReturn()))
        .isEqualTo(200);
    MvcResult administration = mvc.perform(get("/api/admin/journal").cookie(session)).andReturn();
    assertThat(code(administration)).isEqualTo("TWO_FACTOR_REQUIRED");
    MvcResult patients = mvc.perform(get("/api/patients").cookie(session)).andReturn();
    assertThat(status(patients)).isEqualTo(403);
    assertThat(code(patients)).isEqualTo("PRACTITIONER_ROLE_REQUIRED");
  }

  @Test
  void nothingChangesForAPractitionerOrWithoutASession() throws Exception {
    UUID practitioner = practitioner("Dr Praticien", "approved");
    Cookie session = sessionOf(practitioner);
    assertThat(status(mvc.perform(get("/api/patients").cookie(session)).andReturn()))
        .isEqualTo(200);
    assertThat(status(mvc.perform(get("/api/me/profile").cookie(session)).andReturn()))
        .isEqualTo(200);
    MvcResult administration = mvc.perform(get("/api/admin/journal").cookie(session)).andReturn();
    assertThat(status(administration)).isEqualTo(403);
    assertThat(code(administration)).isEqualTo("ADMIN_ROLE_REQUIRED");

    MvcResult anonymous = mvc.perform(get("/api/patients")).andReturn();
    assertThat(status(anonymous)).isEqualTo(401);
    assertThat(code(anonymous)).isEqualTo("UNAUTHENTICATED");
  }
}
