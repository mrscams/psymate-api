-- Réduction des types de liens de huit à cinq (G Q112, remplace G Q12 sur ce point).
-- Rien n'est supprimé ni converti : les lignes de link_type restent, les liens existants de type
-- caused_by, follows ou part_of gardent leur type et se lisent avec leur libellé d'origine. Un type
-- inactif n'est plus proposé (GET /api/vocabulary/link-types) ni accepté à l'écriture.

-- Types retirés de la saisie.
UPDATE link_type SET active = false WHERE code IN ('caused_by', 'follows', 'part_of');

-- co_occurs devient le lien neutre « lié à » : code, caractère non orienté et matrice inchangés.
-- label_ar reste celui de V17 (« يتزامن مع », « survient avec ») : le glossaire arabe du web
-- (psymate-web/docs/design/arabe-glossaire.md, section 6) n'a pas encore de terme pour « lié à »
-- (règle M4.3 : aucun terme métier arabe hors du glossaire).
UPDATE link_type SET label_fr = 'lié à', label_en = 'related to' WHERE code = 'co_occurs';

-- Ordre d'affichage : les cinq actifs d'abord, le neutre en dernier ; treats avant worsens pour
-- être le premier type proposé depuis un médicament. Les trois retirés suivent, dans leur ordre
-- d'origine.
UPDATE link_type AS t SET sort_order = v.sort_order
FROM (VALUES
  ('triggers',  1),
  ('treats',    2),
  ('worsens',   3),
  ('relieves',  4),
  ('co_occurs', 5),
  ('caused_by', 6),
  ('follows',   7),
  ('part_of',   8)
) AS v(code, sort_order)
WHERE t.code = v.code;
