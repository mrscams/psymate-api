package com.psymate.vocabulary.api;

import java.util.List;
import java.util.Optional;

/**
 * Façade des types de liens et de leur matrice source/cible. Deux usages distincts depuis G Q112
 * (types retirés de la saisie, mais encore portés par d'anciens liens) : l'écriture ne connaît que
 * les types actifs, la lecture connaît tout le catalogue.
 */
public interface LinkTypeCatalog {

  /**
   * Types proposés à la saisie, triés par {@code sortOrder} : les seuls admis pour créer un lien ou
   * en changer le type.
   */
  List<LinkTypeView> activeLinkTypes();

  /**
   * Types retirés de la saisie ({@code active = false}), triés par {@code sortOrder} : pour
   * afficher le libellé et le trait d'un lien ancien, jamais pour proposer un type.
   */
  List<LinkTypeView> retiredLinkTypes();

  /**
   * Type du catalogue par code, <strong>actif ou retiré</strong> : sert à lire un lien existant
   * (libellé, sens, filtre du graphe), y compris un lien ancien dont le type n'est plus proposé.
   * Jamais pour valider une écriture : passer par {@link #activeLinkTypes()}.
   */
  Optional<LinkTypeView> findByCode(String code);
}
