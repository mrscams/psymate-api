package com.psymate.vocabulary.repository;

import com.psymate.vocabulary.model.LinkType;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Lecture seule du catalogue {@code link_type}. Interne au module. {@code findById} rend aussi un
 * type retiré ({@code active = false}, G Q112) : c'est la lecture d'un lien existant.
 */
public interface LinkTypeRepository extends JpaRepository<LinkType, String> {

  List<LinkType> findByActiveTrueOrderBySortOrder();

  List<LinkType> findByActiveFalseOrderBySortOrder();
}
