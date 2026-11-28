# tools/seed : données fictives et tests de charge (M7-01)

Générateur de patients fictifs, de leur agenda, de leur Profil 360 et de la prise de rendez-vous en ligne pour PsyMate (C3, E5.5, G Q22, M11-09, M13-03, M14-08), plus une démonstration en arabe (M16-06) et la facturation de démonstration (M15-12). Il n'écrit **jamais** de donnée en SQL : tout passe par l'API REST d'une instance locale, donc par les mêmes règles que l'application (séance obligatoire, versions, matrice des liens E5.3, `author_type = 'practitioner'`). Une seule exception, l'approbation des comptes de Claire et de Karim (voir « Prise de rendez-vous en ligne »).

Projet Maven autonome (`com.psymate.tools:psymate-seed`), **sans aucune dépendance d'exécution** : JDK 21 seul, JSON maison (`Json`), `java.net.http` pour les appels.

## Prérequis

```bash
make up      # Postgres + Mailpit (Mailpit lit les e-mails de confirmation des comptes du seed)
make run     # API sur http://localhost:8080, profil local (par défaut)
```

## Commandes

```bash
make seed SIZE=small    # défaut : 5 patients, environ 200 entrées chacun (moins de 2 minutes)
make seed SIZE=medium   # 100 patients ordinaires + 5 dossiers lourds (voir « Tailles »)
make seed SIZE=demo     # le patient DEMO seul
make perf               # tests de charge : ./mvnw -B -Pperf verify, rapport dans target/perf-report.md
```

`make seed` compile l'outil (`./mvnw -q -f tools/seed/pom.xml ... package`) puis lance :

```bash
java -cp tools/seed/target/classes com.psymate.seed.Seed --size small|medium|demo \
     [--api http://localhost:8080] [--mailpit http://localhost:8025] [--workers N] [--seed 20261101] \
     [--pg-container NOM]
```

- `--workers` : nombre de workers parallèles (défaut : le plus petit de 8 et du nombre de patients à créer). Chaque worker a ses propres sessions HTTP et donc sa propre enveloppe de limitation de débit (600 requêtes par minute et par session, G Q24) ; un `429` est rejoué après `Retry-After`.
- `--pg-container` : conteneur Postgres où approuver les comptes du seed (défaut : celui du service `postgres` de `docker compose`, fichier `docker-compose.yml` cherché depuis le dossier courant en remontant). Nom de la forme `[A-Za-z0-9][A-Za-z0-9_.-]*`, sans tiret initial (sinon code de sortie 2). Inutile si les comptes sont déjà approuvés.
- `--seed` : graine du générateur (défaut `20261101`). Même graine, même jour : même jeu de données. Les dates sont relatives à aujourd'hui (minuit UTC), toutes les séances générées sont passées.

Sous Windows sans shell POSIX, `make` ne sait pas lancer `./mvnw` : exécuter les deux commandes ci-dessus à la main (ou depuis Git Bash).

## Comptes et mot de passe

| Praticien | E-mail | Profession | Patients (small, medium) |
| --- | --- | --- | --- |
| Claire Martin | `claire.seed@example.test` | psychologue | environ 40 % ; le patient DEMO |
| Karim Haddad | `karim.seed@example.test` | psychiatre | environ 60 %, surtout les médicaments |
| Nour Benali | `nour.seed@example.test` | psychologue | le seul patient `SEED · Youssef A.`, dossier en arabe (voir « Démonstration en arabe ») |

Mot de passe unique des trois comptes : `Donnees-Fictives-2026` (valeur de développement, sans valeur hors du poste local). Les comptes sont créés au premier lancement (inscription, confirmation de l'e-mail par le lien lu dans Mailpit, connexion) ; ensuite le seed se contente de se connecter.

## Tailles

| Taille | Contenu | Durée indicative |
| --- | --- | --- |
| `demo` | 1 patient `DEMO · Camille R.` (Claire), 18 mois, **exactement 20 séances**, 88 entrées et 25 informations de profil écrites à la main (`DemoStory`) | environ 16 s |
| `small` | 5 patients ordinaires (2 chez Claire, 3 chez Karim), 180 à 220 entrées chacun sur 1 à 4 ans | environ 20 s |
| `medium` | **100 patients ordinaires** (environ 200 entrées) **+ 5 dossiers lourds** (2 000 entrées, environ 1 500 liens, 10 ans) | environ 9 min d'écriture (voir ci-dessous) |

**Pourquoi `medium` n'est pas « 100 patients × 2 000 entrées »** : le seed passe par l'API, et un dossier de 2 000 entrées sur 10 ans représente environ 2 500 requêtes (entrées, ouverture et clôture de chaque séance, corrections). 100 de ces dossiers demanderaient 250 000 requêtes, soit plus de 50 minutes au débit autorisé de 8 workers (8 × 600 par minute), sans compter le temps serveur : intenable pour un jeu de données de développement. `medium` est donc « 100 × environ 200 + 5 lourds » ; les cibles de latence de A6 se mesurent sur les dossiers lourds (5 000 entrées au plus dans A6), pas sur le nombre de patients, car toutes les requêtes sont bornées à un patient (index sur `patient_id`). `make perf` mesure un dossier lourd isolé, dans une base de test jetable.

Mesure de `medium` (8 workers, API locale, poste de développement) : environ 50 000 requêtes, **9 minutes** d'écriture, plus le contrôle final (lecture seule, 32 000 éléments de timeline). La limite de 600 requêtes par minute et par session est le facteur limitant : 8 workers donnent au mieux 4 800 requêtes par minute. Plus de workers accélèrent d'autant (`--workers 16`), au prix d'une charge plus forte sur l'API locale.

## Ce que génère le seed (C3)

- Prénoms fictifs (plus de 60) et initiale du nom ; naissance entre 1958 et 2006 (adulte au début de l'historique) ; `displayName` du type `SEED · Léa M.` (ou `DEMO · Camille R.`).
- Historique de 1 à 4 ans (dossiers lourds : 10 ans ; DEMO : 18 mois) ; séances toutes les 1 à 3 semaines, de 8 h à 19 h UTC, 20 à 60 minutes, surtout en présentiel.
- Situations thématiques (travail, couple, famille, deuil, santé, études, argent, sommeil, logement, amitiés, projets) qui s'ouvrent à une séance et se ferment 1 à 18 mois plus tard (PATCH), 3 au plus actives en même temps, 2 à 3 encore ouvertes à la fin.
- Ressentis dont l'émotion vient des situations actives et dont l'intensité vaut 2 à 4, plus 2 par situation négative active, plus un bruit, bornée à 0..10 (sans situation active : calme, sérénité, joie, intérêt, entre 2 et 6) ; la vue d'ensemble et le graphe montrent donc des motifs.
- Événements, notes de séance (corpus de plus de 40 phrases), médicaments avec changements de posologie (nouvelle entrée et fin de période posée sur la précédente), surtout chez Karim.
- Liens manuels plausibles qui respectent la matrice E5.3, sans doublon, 20 au plus par entrée, vers des entrées antérieures seulement ; les dossiers lourds ont des situations pivots (plus de 80 liens).
- Environ 10 % de dates imprécises (jour, mois, année, période, phase de vie « enfance »), environ 5 % d'entrées privées (notes, ressentis, événements), tags du patient posés sur environ 30 % des entrées.
- `DemoStory` (G Q22) : récit écrit à la main de Camille R. : surmenage au travail, arrêt, sertraline 50 puis 100 mg, reprise à mi-temps, tensions de couple, deuil d'une grand-mère raconté sept mois après (précision « mois »), réflexion sur le travail. Deux situations restent actives, trois entrées sont privées. **À relire par le propriétaire du projet** avant d'être utilisé pour l'onboarding.

Le plan est produit par un générateur pur et déterministe (`Scenario`, sans HTTP) puis vérifié (`Scenario.validate` : séance pour toute entrée, matrice, doublons, précisions, visibilités) **avant** la première écriture.

## Agenda de démonstration (M11-09, tailles `small` et `medium`)

Après les patients, le seed pose l'agenda de chaque praticien du plan (`AgendaScenario`, générateur pur et déterministe, puis `AgendaSeeder`), **par l'API** comme le reste : `POST /api/appointments` (avec `recurrence` pour une série) puis `POST /api/appointments/{id}/cancel`. C'est donc l'application qui pose `tenant_id`, `practitioner_id`, `series_id` et `cancelled_at` (contrainte `ck_appointment_cancel`) et qui refuse un patient archivé (`PATIENT_ARCHIVED`).

- Patients : ceux du praticien encore actifs dont le nom commence par `SEED · ` ou `DEMO · ` (le patient DEMO reçoit donc des rendez-vous s'il a été créé avant).
- 8 semaines du lundi au dimanche, à Paris : 4 passées et 4 à venir ; la semaine courante compte parmi les semaines à venir du lundi au mercredi (4 semaines avant elle, 3 après), parmi les passées du jeudi au dimanche (3 avant, 4 après). Tous les rendez-vous tiennent dans [maintenant − 5 semaines, maintenant + 5 semaines].
- 11 à 16 rendez-vous par semaine dont **un annulé** (10 à 15 actifs) ; la semaine courante en compte 15, soit **14 actifs** comme la maquette (fiche 15) ; **un « à confirmer »** (`tentative`) par semaine.
- Du lundi au samedi, heures pleines de 8 h à 18 h (9 h à 12 h le samedi, au moins un rendez-vous le samedi), fin au plus tard à 19 h, sans chevauchement ; 50 ou 60 min au cabinet, 45 min en visio, 30 min au téléphone.
- 70 % cabinet, 20 % visio, 10 % téléphone sur l'ensemble des occurrences.
- Trois séries hebdomadaires (6, 4 et 4 occurrences, même `seriesId`), une note de planification sur environ un rendez-vous sur huit.
- Les rendez-vous passés restent `planned` (ou `tentative`) : aucune séance n'y est rattachée.
- Avec `small`, Claire n'a que 2 patients : ils reviennent plusieurs fois par semaine ; `medium` donne un agenda plus réaliste.

Idempotence : si la fenêtre des 8 semaines contient déjà un rendez-vous (annulé compris) d'un patient du seed, l'agenda du praticien n'est pas réécrit (« déjà présent »). Un `make seed` lancé une semaine plus tard ne complète donc pas la nouvelle semaine : `make db-reset` puis `make seed` repart d'un agenda centré sur aujourd'hui. Si une erreur interrompt l'écriture de l'agenda (réponse inattendue de l'API), les rendez-vous déjà créés restent et l'agenda est partiel ; une relance le voit « déjà présent » et ne le complète pas : `make db-reset` puis `make seed`.

`SeedAgendaPerfIT` (profil `perf`, comme les autres tests qui importent `com.psymate.seed`) exécute le seed `small` par MockMvc sur deux praticiens neufs et vérifie les critères de M11-09 : `make perf`, ou seul `./mvnw -B -Pperf verify -Dit.test=SeedAgendaPerfIT`. `AgendaScenarioTest` (tests unitaires de l'outil, lancés par la CI) vérifie le plan sans réseau.

## Profil 360 (M13-03, toutes tailles)

Chaque patient du plan porte son Profil 360 (`PatientPlan.profile`, J3) : des informations durables sur la personne, hors séance, écrites **par l'API** après son dossier, une par `POST /api/patients/{id}/profile-items` (jamais par SQL). Une information n'est pas une entrée : elle n'appartient à aucune séance (G Q63).

- `small`, `medium` (`ProfileGenerator`, générateur pur et déterministe, tirage séparé de celui du dossier) : 0 à 25 informations par patient, environ **un patient sur cinq sans aucune information** (état vide de l'onglet ; sur les 5 patients de `small` le hasard peut n'en donner aucun, le test vérifie le ratio sur les 105 patients de `medium`), réparties sur les quatre rubriques (`history` environ 40 %, `family` 25 %, `health` 17 %, `values_goals` 18 %), sans doublon dans un profil. Dans `history`, environ la moitié des informations ont une année et un libellé (« 2009 », « Vers 2012 », « 2004 – 2007 »), trois sur dix un libellé sans année (« Enfance », « Adolescence »), deux sur dix aucune période ; les années tombent entre la naissance du patient et aujourd'hui.
- `demo` : le profil de Camille R. est écrit à la main (`DemoStory.profile`) et suit le récit des séances : 11 informations d'histoire (dont « Petite enfance » et « Enfance » sans année, et une sans période), 6 proches (Mathieu, Élise, sa mère, Mamie Jeanne, Sophie, ses amies de l'agence), 4 informations de santé, 4 valeurs et projets. Les années récentes suivent les séances (décès, arrêt de travail, reprise).
- `Scenario.validate` vérifie le profil avant toute écriture : rubrique connue, titre de 1 à 200 caractères, détail de 2 000 au plus, période seulement dans `history` (libellé de 60 au plus, année de 1900 à 2100), plafond de 500 informations (G Q70).
- Un patient déjà présent est ignoré en entier : son profil n'est ni complété ni dupliqué.

## Prise de rendez-vous en ligne (M14-08, tailles `small` et `medium`)

Après l'agenda, le seed ouvre la prise de rendez-vous en ligne (document K, G Q71 à Q82) des deux praticiens (`BookingScenario`, pur et déterministe, puis `BookingSeeder`) :

| Praticien | Fiche publique | Réglages `booking.*` | Demandes |
| --- | --- | --- | --- |
| Claire Martin (démonstration) | `/praticiens/claire-martin`, Lyon, publiée | `manual` ; lundi à vendredi 09:00–12:00 et 14:00–18:00 ; créneaux de 60 min ; délai 24 h ; horizon 28 jours ; `in_person`, `video` ; `Europe/Paris` | 2 en attente (`tentative`, `origin = online`), 1 confirmée (`planned`), toutes dans les sept jours à venir |
| Karim Haddad (second praticien) | `/praticiens/karim-haddad`, Villeurbanne, publiée | `auto` ; mardi 14:00–17:00 et jeudi 09:00–12:00 ; créneaux de 45 min ; délai 24 h ; horizon 28 jours ; `video`, `phone` | aucune |

Les slugs sont ceux que l'API génère depuis le nom du compte (`claire-martin`, `karim-haddad` sur une base neuve ; le seed lit et affiche le slug réel).

1. **Approbation, seule écriture SQL** (`LocalApproval`). Une fiche ne se publie, et la prise de rendez-vous n'est offerte, que pour un praticien approuvé. Dans l'application, l'approbation est la décision d'un administrateur (`POST /api/admin/verifications/{id}/decision`). La passer par l'API serait possible mais disproportionné pour un seed : il faudrait lancer une seconde application (`make admin`) et lire son mot de passe à usage unique, activer la double authentification TOTP, déposer un justificatif pour chaque praticien, et laisser en base un compte administrateur durable dont personne n'a besoin. Les IT approuvent déjà leurs praticiens en SQL (par exemple `PublicBookingFixtures`). Si `GET /api/auth/session` ne dit pas `approved`, le seed lance donc `docker exec -i <conteneur> psql … -c "UPDATE practitioner SET verification_status = 'approved', verified_at = now() …"` sur les seuls comptes `claire.seed@example.test` et `karim.seed@example.test` encore en `docs_pending`, `under_review` ou `needs_more`, puis relit la session. Aucune autre ligne n'est écrite en SQL.
2. **Fiche d'annuaire** : `PUT /api/me/profile` (ville, contact affiché en `example.test`, téléphone de la plage réservée à la fiction `06 39 98`) puis `POST /api/me/profile/publish`, si elle n'est pas déjà publiée.
3. **Réglages** : `PATCH /api/me/preferences` avec les huit clés `booking.*`, si `booking.enabled` n'est pas déjà vrai.
4. **Demandes de Claire, par le parcours public complet**, comme un visiteur : `GET /api/public/booking/practitioners/claire-martin/slots`, choix de trois créneaux sur trois jours distincts (le créneau du milieu de chaque jour), `POST …/requests` (prénom, nom, adresse `*.rdv@example.test`, téléphone fictif ou aucun, consentement, formulaire affiché 30 s plus tôt), lien de vérification lu dans Mailpit (comme la confirmation des comptes et comme les IT), `POST /api/public/booking/requests/verify`. Chaque demande a donc sa ligne `booking_request` vérifiée, et l'API pose elle-même `origin = online`, `guest_email` et le statut `tentative` (mode `manual`). La troisième est confirmée par Claire (`POST /api/appointments/{id}/confirm`). Le demandeur et Claire reçoivent les e-mails de K dans Mailpit.

Idempotence, demandeur par demandeur (`BookingScenario.toWrite`) : un demandeur qui a déjà un rendez-vous `origin = online` à son adresse (`guest.email`, annulé compris) entre 31 jours avant et 31 jours après aujourd'hui n'est pas réécrit ; seuls les absents passent par le parcours public, et Nadia est confirmée si elle est encore en attente. Une relance après une interruption (un `429`, un échec de confirmation) complète donc ce qui manque. Les trois demandes coûtent 3 des 5 créations par heure et par IP (G Q79) : sur une même API locale, un second `make db-reset` puis `make seed` dans l'heure peut recevoir un `429` ; le seed s'arrête alors avec un message (relancer une heure plus tard, ou redémarrer l'API). Un `429` du plafond public de 60 requêtes par minute (créneaux, vérification) donne aussi un message, et une relance une minute plus tard suffit. En mode `manual`, une demande sans réponse est annulée d'office 72 h après sa vérification ou au début du créneau (G Q82) : quelques jours plus tard, `GET /api/agenda/requests` n'en montre plus, et `make db-reset` puis `make seed` les recrée.

Contrôle final (lecture) : `GET /api/public/booking/practitioners/{slug}` répond `200` pour les deux praticiens, chacun a des créneaux sur 28 jours, et chaque demandeur est à sa place (`BookingScenario.problems`) : Inès et Hugo en attente (`tentative`), Nadia confirmée (`planned`), une annulation par expiration étant seule tolérée ; un demandeur absent ou dont la demande a été refusée ou annulée fait échouer le contrôle (code de sortie 1). Exemple au premier passage : `Prise de rendez-vous en ligne : Claire /claire-martin (manual, 98 créneaux sur 28 jours, 2 demandes en attente ; 3 demande(s) écrite(s), Nadia confirmée), Karim /karim-haddad (auto, 24 créneaux) ; fiches publiques 200 et 200 ; approuvés en SQL : claire.seed@example.test, karim.seed@example.test : OK` ; à la relance, `0 demande(s) écrite(s)`. `BookingScenarioTest` vérifie sans réseau les réglages, les données fictives, le choix des créneaux, la décision « qui reste à écrire » et la requête d'approbation.

## Démonstration en arabe (M16-06, tailles `small` et `medium`)

Après la prise de rendez-vous en ligne, le seed écrit la démonstration en arabe du jalon M16 (G Q96 à Q102, `docs/M-plan-version-arabe-api.md`), **par l'API seulement** (`ArabicStory`, pur et déterministe, puis `ArabicSeeder`). Identifiants stables, pour les e2e arabes du web :

| Quoi | Valeur |
| --- | --- |
| Compte | `nour.seed@example.test` (Nour Benali, psychologue), mot de passe du seed |
| Préférence `locale` | `ar` (`PATCH /api/me/preferences`) ; colonne `practitioner.locale` = `ar` (inscription avec `Accept-Language: ar`, e-mail de confirmation en arabe) |
| Patient | `SEED · Youssef A.` (Youssef Amrani, né le 12 avril 1988, « il »), seul patient du compte |
| Dossier | 3 séances passées (il y a 42, 28 et 14 jours, reportées au lundi un week-end), closes avec un compte rendu en arabe ; 9 entrées, 7 liens |

- **Huit entrées en arabe standard moderne**, titre et texte : deux situations (« ضغط متواصل في العمل », « صعوبات في النوم »), un événement (« اجتماع متوتر مع المدير »), trois ressentis (« قلق مساء الأحد », anxiété 7 ; « خزي بعد الاجتماع », honte 6 ; « هدوء نسبي », calme 4), deux notes (« سبب الاستشارة », « تقدّم تدريجي »).
- **Une note qui mêle arabe et français dans une même phrase** : titre « Vocabulaire du patient : « تعب في الرأس » », texte « Le patient parle de « تعب في الرأس » pour décrire sa fatigue du soir, et il ajoute que le dimanche « القلق يبدأ من الظهر » bien avant la reprise du travail. »
- Le texte parle du patient au masculin grammatical de « المريض » (forme générique du glossaire, règle 4) ; chiffres latins partout (Q101). Il contient exprès des formes que la recherche mot à mot distingue (article collé, ta marbuta, alif avec ou sans hamza, singulier et pluriel : « النوم » et « نوم », « الاجتماع » et « الاجتماعات », « صعوبة » et « صعوبات ») : M16-32 mesurera dessus ce que la recherche actuelle trouve et manque.
- Le compte n'est **ni approuvé ni publié** : il n'a ni fiche d'annuaire, ni agenda, ni prise de rendez-vous, et aucune écriture SQL ne le concerne (`LocalApproval` ne touche que Claire et Karim). Il ne fait pas partie de l'énumération `Practitioner` : l'agenda, la prise de rendez-vous et les tests de performance, qui la parcourent, ne changent pas.
- Claire et Karim ne changent pas : leurs requêtes portent toujours `Accept-Language: fr`.

Idempotence : la préférence n'est posée que si elle ne vaut pas déjà `ar`, et le dossier n'est écrit que si `SEED · Youssef A.` n'existe pas chez Nour (comme les autres patients ; un dossier interrompu est archivé pour être recréé à la relance).

Contrôle final (lecture, `Accept-Language: ar`) : la préférence vaut `ar`, chaque titre du plan se relit tel quel dans la timeline, et les catalogues portent leur libellé arabe : `labelAr` sur les 29 émotions globales (`GET /api/vocabulary/emotions`), les types d'entrée et les types de lien, `inverseLabelAr` sur les types de lien orientés ; le dossier passe aussi par le contrôle commun (`authorType`, `sessionId`). Exemple au premier passage : `Démonstration en arabe : nour.seed@example.test, préférence locale = ar (posée maintenant) ; dossier « SEED · Youssef A. » créé (3 séances, 9 entrées, 7 liens) ; catalogues lus avec Accept-Language: ar : labelAr sur 29/29 émotions globales, 6/6 types d'entrée, 8/8 types de lien, inverseLabelAr sur 7/7 types orientés : OK` ; à la relance, `Démonstration en arabe : nour.seed@example.test, préférence locale = ar (déjà posée) ; dossier « SEED · Youssef A. » déjà présent ; catalogues lus avec Accept-Language: ar : labelAr sur 29/29 émotions globales, 6/6 types d'entrée, 8/8 types de lien, inverseLabelAr sur 7/7 types orientés : OK`. `ArabicStoryTest` vérifie sans réseau le plan (règles de E, types et textes en arabe, entrée mixte, chiffres latins, comptes rendus), le compte, et les décisions de `ArabicSeeder` (préférence, titres relus, catalogues).

## Facturation de démonstration (M15-12, tailles `small` et `medium`)

Après la démonstration en arabe, le seed écrit la facturation (document L, `docs/L-plan-facturation-api.md`) de Claire et de Karim, **par l'API seulement** (`BillingScenario`, pur et déterministe, puis `BillingSeeder`). Nour n'a pas de facturation : ses 3 séances closes restent à facturer (écoute de `SessionClosed`), le seed n'y touche pas. `SIZE=demo` n'écrit aucune facturation.

| Quoi | Claire Martin (démonstration) | Karim Haddad |
| --- | --- | --- |
| Réglages (`PUT /api/me/billing-settings`) | SIRET factice `99000123400014` (clé de Luhn valide), `health_exempt`, « Cabinet de psychologie, 14 rue des Exemples, 69003 Lyon », `cabinet.claire.seed@example.test`, `+33 6 39 98 00 01`, préfixes `F` et `AV`, échéance à réception, ordre des chèques « Claire Martin », modes acceptés virement, chèque, espèces, carte, mention de bas de page | SIRET `99000567800018`, « Cabinet de psychiatrie, 27 avenue des Essais, 69100 Villeurbanne », `cabinet.karim.seed@example.test`, `+33 6 39 98 00 02`, le reste comme Claire |
| Prestations | Séance individuelle (50 min, 60 €, par défaut), Séance de couple (80 min, 90 €), Compte rendu écrit (30 €) | Consultation de suivi (30 min, 55 €, par défaut), Consultation longue (60 min, 80 €), Compte rendu écrit (30 €) |
| Profils de facturation (`billing-profile`) | patients d'indice 0, 3, 6… (par nom) : une adresse ; 1, 4, 7… : une adresse et un tarif de 50 € ; les autres rien | même règle, tarif de 45 € |

Pas d'IBAN : la route exige le mot de passe, et la démonstration n'en a pas besoin (`showBankDetails` faux).

**Séances.** Chaque séance close par le seed devient « à facturer » (écoute de `SessionClosed`), soit des années d'historique, alors que l'application ne reprend pas les séances closes avant sa mise en service (L10). Les patients facturés sont les 4 premiers par nom ; pour chacun, les séances les plus récentes (de kind `session` et closes, lues une à une par `GET /api/entries/{id}` : la séance d'accueil est écartée) servent de matière, 16 au moins en tout en plus de la plus récente de chacun ; leurs séances plus anciennes sont écartées (`POST …/dismiss`, réparties sur plusieurs sessions au-delà de 150). Chez un patient non facturé (`medium`), les séances des 30 derniers jours restent à facturer, les autres sont écartées. Les séances laissées à facturer sont créées tout de suite (`POST …/restore`), sans attendre l'écoute asynchrone. Toutes les séances closes ont donc leur ligne `billable_session` à la fin du premier passage.

**Factures**, de la plus ancienne à la plus récente, sur les séances de matière par ordre chronologique (date d'émission : le lendemain de la séance, jamais dans le futur, jamais avant la précédente : l'API refuse une émission antérieure à la dernière de la suite). `AAAA` est l'année de la date d'émission : la suite est annuelle, et un seed lancé début janvier peut donc numéroter sur deux années (par exemple `F-2026-0001` à `F-2026-0006` puis `F-2027-0001` à `F-2027-0004`) ; les avoirs, datés d'aujourd'hui, suivent l'année en cours :

| Numéro | Statut à la fin | Comment |
| --- | --- | --- |
| `F-AAAA-0001` | `paid` | réglée en espèces à l'émission (`alreadyPaid`) |
| `F-AAAA-0002` | `paid` | chèque reçu quatre jours plus tard (`POST …/payments`, référence) |
| `F-AAAA-0003` | `void` | annulée par l'avoir total `AV-AAAA-0001` (« erreur de destinataire ») ; sa séance redevient à facturer |
| `F-AAAA-0004` | `paid` | virement reçu six jours plus tard |
| `F-AAAA-0005` | `due`, **en retard** | échéance à réception, rien de payé ; si sa séance date d'hier, émise hier (jamais aujourd'hui, sinon elle ne serait pas en retard) ; impossible seulement si la précédente est déjà émise aujourd'hui (le seed s'arrête alors avec un message) |
| `F-AAAA-0006` | `partial` | une séance et une ligne libre « Compte rendu écrit » (30 €) ; avoir partiel `AV-AAAA-0002` sur la ligne libre (motif `other`, « Compte rendu finalement non demandé ») ; échéance dans 15 jours |
| `F-AAAA-0007` | `paid` | réglée par carte à l'émission |
| `F-AAAA-0008` | `partial` | 20 € reçus par chèque aujourd'hui ; échéance dans 15 jours |
| `F-AAAA-0009` | `paid` | « autre moyen » (CESU) reçu aujourd'hui |
| `F-AAAA-0010` | `due` | échéance dans 15 jours |
| brouillon | `draft` | une séance au tarif retenu |
| brouillon | `draft` | une séance facturée avec la seconde prestation (ligne de séance donnée) |

Restent à facturer : la séance la plus récente de chaque patient facturé, les plus anciennes séances de matière non facturées et celle de la facture annulée ; la plus récente des autres est écartée. Les « écartées » (`dismissedCount`, `/dismissed` : 90 derniers jours) reflètent la mise en service simulée : cette séance, les séances des patients facturés plus anciennes que la matière mais de moins de 90 jours, et en `medium` les séances de 30 à 90 jours des patients non facturés ; les séances écartées plus anciennes n'y figurent plus. Une prestation par défaut existe : aucune séance n'est sans tarif (`rateSource none` impossible), donc `billableWithoutRate` vaut 0, seule case nulle du résumé.

Idempotence : réglages, prestations (par libellé) et profils sont relus et seuls les écarts sont écrits ; les séances et les factures ne sont écrites que si `GET /api/invoices` est vide (« factures déjà présentes » sinon), comme l'agenda. Une écriture interrompue au milieu des factures n'est pas complétée par une relance : le contrôle final le signale, et `make db-reset` puis `make seed` repart de zéro.

Contrôle final (lecture), pour Claire et Karim : `GET /api/billing/summary` non nul dans chaque case (`collected` et `paymentCount` au seul passage qui écrit les factures, voir plus bas ; `outstanding`, `outstandingCount`, `overdue`, `overdueCount`, `billableCount`, `billableAmount` ; `billableWithoutRate` présent), chaque statut de L3.2 (`draft`, `due`, `partial`, `paid`, `void`) sur au moins une facture, une facture en retard, un avoir sur une facture `void` et un avoir partiel, un encaissement net par chacun des cinq modes (`GET /api/payments`, `totals.byMode`). Exemple au premier passage (28 novembre 2026, base neuve) : `Facturation de Claire : réglages enregistrés, 3 prestation(s) créée(s), 2 profil(s) de facturation écrit(s) ; 93 séance(s) écartée(s), 5 laissée(s) à facturer ; 10 factures émises (…), 2 brouillons, 6 paiements, avoirs AV-2026-0001, AV-2026-0002.` puis `Contrôle de la facturation de Claire : factures par statut {draft=2, due=2, paid=5, partial=2, void=1}, 2 avoir(s) ; chiffres collected 8000, paymentCount 2, outstanding 20000, outstandingCount 4, overdue 6000, overdueCount 1, billableCount 6, billableAmount 34000, billableWithoutRate 0 : OK` ; à la relance, `Facturation de Claire : réglages déjà en place, 0 prestation(s) créée(s), 0 profil(s) de facturation écrit(s) ; factures déjà présentes (14), rien d'écrit.` `collected` et `paymentCount` portent sur le mois courant (deux paiements reçus le jour du seed) : relancé un mois plus tard, le seed ne réécrit rien (« factures déjà présentes ») et ces deux cases valent 0 ; elles ne sont donc exigées qu'au passage qui a écrit les factures, et donnent sinon un avertissement (`avertissement : summary.collected = 0 …`) sans changer le code de sortie. `BillingScenarioTest` vérifie sans réseau le plan (chaque statut, un paiement par mode, une facture en retard, les deux avoirs, l'émission chronologique, les séances écartées et laissées à facturer, le déterminisme, le SIRET), les décisions d'idempotence de `BillingSeeder` et les règles du contrôle final.

## Idempotence

Avant d'écrire, le seed liste les patients du praticien (toutes les pages). Un patient du plan dont le `displayName` existe déjà est **ignoré** (compté « déjà présent »). Relancer `make seed` ne duplique donc rien ; seul un plan plus grand ajoute les patients manquants. Si l'écriture d'un patient échoue en route, son dossier partiel est archivé (suppression logique) pour qu'une relance le recrée proprement.

## Garde-fous (code de sortie 2, rien n'est écrit)

1. `--api` et `--mailpit` doivent viser `localhost`, `127.0.0.1` ou `::1`.
2. `GET /actuator/health` doit répondre 200 : sinon « L'API locale ne répond pas sur http://localhost:8080 : lance make up puis make run. »
3. `GET /actuator/info` doit contenir `"profile":"local"` (indicateur posé par `application.yml` dans le seul profil `local`) : sinon « L'API ne tourne pas en profil local : seed refusé. »
4. Mailpit doit répondre.

Codes de sortie : `0` tout est écrit et le contrôle final passe ; `1` erreur d'exécution (réponse HTTP inattendue : statut et corps `problem+json` affichés) ou contrôle final en échec ; `2` garde-fou ou option invalide.

## Contrôle final

Lecture seule, par l'API : pour chaque patient du plan (créé ou déjà présent), pagination de la timeline (200 par page, `includePrivate=true`) et vérification que `authorType` vaut `practitioner` partout et que toute entrée autre qu'une séance porte un `sessionId` ; puis lecture du Profil 360 (`GET /api/patients/{id}/profile-items`) et vérification du tri de J3 (rubriques dans l'ordre `history`, `family`, `health`, `values_goals` ; dans `history`, `periodYear` croissant, absents en dernier, puis `createdAt` ; ailleurs `createdAt`) et de la période réservée à `history`. Affiche par exemple : `Contrôle : 1253 entrées, author_type = practitioner partout, session_id présent partout ; 49 informations de profil, triées, période seulement dans history : OK`. Avec `small` et `medium`, contrôle de la facturation de Claire et de Karim (voir « Facturation de démonstration »).

## Limites

- La séance d'accueil de chaque patient est créée de façon asynchrone par l'application (événement `PatientCreated`), à l'instant de l'écriture : elle est datée d'aujourd'hui et le seed n'y rattache rien (il rattache chaque entrée à une séance explicite qu'il a lui-même ouverte).
- `closedAt` d'une séance est l'instant de clôture, donc celui du seed, pas la fin historique de la séance (qui est `occurred.to`).
- Les corrections (PATCH) créent des versions, sauf dans la fenêtre de grâce de 1 h 15 : comme le seed écrit vite, la plupart des corrections de situations et de médicaments modifient l'entrée en place.
- Les tags du praticien (`travail`, `couple`, `famille`...) sont créés au besoin ; un tag déjà présent est réutilisé.
- Le seed ne supprime rien : `make db-reset` repart d'une base vide.
- Le seed n'écrit qu'une chose en SQL : l'approbation des comptes de Claire et de Karim (voir « Prise de rendez-vous en ligne » ; celui de Nour n'est pas approuvé) ; il lui faut donc `docker` et le conteneur Postgres local.
- L'idempotence se fait sur le nom d'affichage : deux graines différentes (ou deux tailles) peuvent produire le même `SEED · Prénom I.` ; ce patient est alors considéré comme déjà présent et n'est pas recréé.

## Tests de charge (`make perf`)

Le profil Maven `perf` du pom racine ajoute `tools/seed/src/main/java` aux sources de **test** (sans copie ni dépendance) et compile `src/test/java/com/psymate/perf`, ignoré du build par défaut (`./mvnw verify`, CI comprise). `HeavyDossierPerfIT` construit un dossier lourd par l'API (MockMvc, Testcontainers `pgvector/pgvector:pg16`), attend le drainage des événements, lance `ANALYZE`, puis mesure (5 échauffements, 40 exécutions) la timeline, la recherche, la vue d'ensemble et le graphe, et écrit `target/perf-report.md` : p50, p95, max et cible A6 par requête. La cible n'est pas bloquante (le test n'échoue qu'au-delà de 5 s) : c'est le rapport qui dit si elle est tenue.

Paramètres : `-Dperf.entries=2000 -Dperf.links=1500`.
