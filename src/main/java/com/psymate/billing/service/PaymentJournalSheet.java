package com.psymate.billing.service;

import java.util.List;

/**
 * Journal des encaissements prêt à rendre en PDF (export, M15-10) : tous les textes déjà mis en
 * forme, en français. Le rendu ({@link InvoicePdfRenderer}) échappe chaque texte.
 *
 * @param issuerName nom du praticien
 * @param issuerLines titre, adresse, identifiants
 * @param title titre du document (« Journal des encaissements »)
 * @param period période couverte (« Du 1 janvier 2026 au 31 décembre 2026 »)
 * @param columns en-têtes des colonnes
 * @param numeric pour chaque colonne, alignée à droite (montant) ou non
 * @param rows lignes, une cellule par colonne
 * @param totals totaux, le principal marqué {@code big}
 * @param legal mentions sous le tableau
 * @param footer pied de page
 */
record PaymentJournalSheet(
    String issuerName,
    List<String> issuerLines,
    String title,
    String period,
    List<String> columns,
    List<Boolean> numeric,
    List<List<String>> rows,
    List<InvoiceSheet.Total> totals,
    List<String> legal,
    String footer) {

  PaymentJournalSheet {
    issuerLines = List.copyOf(issuerLines);
    columns = List.copyOf(columns);
    numeric = List.copyOf(numeric);
    if (numeric.size() != columns.size()) {
      throw new IllegalArgumentException("un alignement par colonne");
    }
    rows = rows.stream().map(List::copyOf).toList();
    totals = List.copyOf(totals);
    legal = List.copyOf(legal);
  }
}
