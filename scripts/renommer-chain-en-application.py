#!/usr/bin/env python3
"""
Renommage interne : ancienne « Application » (regroupement) -> « Groupe », puis « Chain » -> « Application ».

Mode d'emploi complet : docs/RENOMMAGE-APPLICATION.md

    python3 scripts/renommer-chain-en-application.py --dry-run            # rapport sans rien écrire
    python3 scripts/renommer-chain-en-application.py                      # applique au dépôt courant (backend)
    python3 scripts/renommer-chain-en-application.py --repo /chemin/APP0000
    python3 scripts/renommer-chain-en-application.py --front /chemin/APP0000-UI   # option : le front (Angular)

Principe : renommage mécanique « par identifiant » (jamais par sous-chaîne brute), dans l'ordre
  0. étiquette `chain.groupe` (texte) -> `etiquette`, pour libérer le mot « groupe » ;
  1. Application -> Groupe ;
  2. Chain / Chaine -> Application (ChainDependency -> StepDependency) ;
puis création d'UNE nouvelle migration Flyway `V<n>__renommage_application.sql` (les anciennes ne sont jamais
modifiées) dont le contenu est déduit du schéma réel (migrations rejouées sur H2 en mémoire).

Idempotent : si le renommage est déjà appliqué (plus de Chain.java, Groupe.java présent), le script ne fait rien.
Le script ne dépend que de la bibliothèque standard (Python 3.8+) ; l'introspection du schéma demande `java` et
le classpath Maven hors ligne (`mvn -o dependency:build-classpath`), sinon il se rabat sur ~/.m2.
"""
import argparse
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

# --------------------------------------------------------------------------------------------------
# Règles
# --------------------------------------------------------------------------------------------------

# Identifiants jamais renommés (classes Spring / JDK, classe de démarrage, concepts « application » au sens NOUVEAU).
PROTEGES_EXACTS = {
    "Application", "ApplicationTests",  # classes de démarrage com.homelab.app.* (traitées par fichier, voir FICHIERS_PROTEGES)
    "SpringApplication", "SpringBootApplication", "SpringApplicationBuilder", "ConfigurableApplicationContext",
    "ApplicationContext", "ApplicationRunner", "ApplicationReadyEvent", "ApplicationArguments",
    "ApplicationEventPublisher", "ApplicationContextInitializer",
}
# Fragments : tout identifiant qui les contient est laissé tel quel.
PROTEGES_FRAGMENTS_P1 = ("ErreurApplication", "ErreursApplication", "LiensApplications", "ApplicationView",
                         "applicationCount", "SpringApplication", "ApplicationContext", "ApplicationRunner",
                         "ApplicationReady", "ApplicationArguments", "ApplicationEvent")
# Sous-chaîne (type de job SUB_CHAIN) : on garde le vocabulaire « sous-chaîne ».
PROTEGES_FRAGMENTS_P2 = ("SousChaine", "sousChaine", "souschaine", "subchain", "SubChain", "Subchain")

# Classes de démarrage : ces fichiers ne sont pas modifiés (le mot Application y désigne la classe Spring Boot).
FICHIERS_PROTEGES = {
    "src/main/java/com/homelab/app/Application.java",
    "src/test/java/com/homelab/app/ApplicationTests.java",
}
# Fichiers dont les chaînes littérales ne sont jamais réécrites (clés de JSON d'instantanés immuables en base).
FICHIERS_SANS_CHAINES = {
    "ChainSnapshotService.java", "ReconstructeurDeConception.java", "ComparateurDeVersions.java",
}
# Tests de migration : la méthode de chargement des données (schéma d'AVANT migration) garde les anciens noms.
METHODES_ANCIEN_SCHEMA = {"MigrationHierarchieSupport.java": ("charger",)}
# Tests qui migrent jusqu'à une version cible puis chargent des données : tout ce qui sépare la migration partielle
# (`.target("N")`) de la migration complète suivante (`.migrate()` sans cible) garde les anciens noms.
FICHIERS_REGION_ANCIEN_SCHEMA = {"MigrationHierarchieVolumePostgresTest.java"}
FICHIERS_MIGRATION_ANCIEN_SCHEMA_ENTIER = ()  # fichiers laissés intacts

# Mots qui trahissent une chaîne SQL / JPQL (on y renomme aussi les mots simples).
RE_SQL = re.compile(r"\b(select|from|where|update|delete|insert|join|set|alter|create|drop)\b", re.I)
# Fragment de requête sans mot-clé SQL (ex. "and (:toutes = true or c.application.code in :codes)") :
# paramètre nommé `:nom` ou chemin d'alias `c.attribut`.
RE_JPQL_FRAGMENT = re.compile(r"(?<![\w:]):[A-Za-z_]\w*|(?<![\w.])[a-z]{1,3}\.(?!g\b|e\b)[a-z]\w*")
RE_SEGMENTS = re.compile(
    r'"""[\s\S]*?"""'                      # bloc de texte
    r'|"(?:\\.|[^"\\\n])*"'                # chaîne
    r"|'(?:\\.|[^'\\\n])*'"                # caractère
    r'|//[^\n]*'                           # commentaire ligne
    r'|/\*[\s\S]*?\*/'                     # commentaire bloc
)
RE_IDENT = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")

SPECIAUX_P2 = [("ChainDependency", "StepDependency"), ("chainDependency", "stepDependency"),
               ("chain_dependency", "step_dependency"), ("ChainDependencies", "StepDependencies"),
               ("chainDependencies", "stepDependencies")]


def est_majuscule(tok):
    return tok.upper() == tok and any(c.isalpha() for c in tok)


def identifiant_compose(tok):
    """Vrai pour camelCase, snake_case ou Capitalisé composé (jamais pour un simple mot)."""
    return "_" in tok or re.search(r"[a-z][A-Z]", tok) is not None


def p0(tok):
    return {"groupe": "etiquette", "getGroupe": "getEtiquette", "setGroupe": "setEtiquette"}.get(tok, tok)


def p1(tok):
    if est_majuscule(tok) or tok in PROTEGES_EXACTS and tok != "Application":
        return tok
    if any(f in tok for f in PROTEGES_FRAGMENTS_P1):
        return tok
    if "Application" not in tok and "application" not in tok:
        return tok
    return tok.replace("Application", "Groupe").replace("application", "groupe")


def p2(tok):
    if est_majuscule(tok):
        return tok
    if any(f in tok for f in PROTEGES_FRAGMENTS_P2):
        return tok
    for a, b in SPECIAUX_P2:
        tok = tok.replace(a, b)
    if not re.search(r"[Cc]hain", tok):
        return tok
    return (tok.replace("Chaine", "Application").replace("chaine", "application")
               .replace("Chain", "Application").replace("chain", "application"))


def renommer_nom(tok):
    """Composition des deux passes pour un nom de fichier / d'identifiant."""
    return p2(p1(tok))


def appliquer(texte, fonction, plein):
    """Applique `fonction` aux identifiants de `texte`. plein=False : seulement les identifiants composés."""
    def rempl(m):
        tok = m.group(0)
        if not plein and not identifiant_compose(tok):
            return tok
        return fonction(tok)
    return RE_IDENT.sub(rempl, texte)


def renommer_segment(kind, seg, fns, sans_chaines):
    if kind == "code":
        for f in fns:
            seg = appliquer(seg, f, True)
        return seg
    if kind == "string":
        if sans_chaines:
            return seg
        # Les chaînes littérales sont renommées « en plein » (messages, requêtes, chemins, données de test) pour que
        # le code et les assertions des tests restent cohérents. Exceptions : types de média (application/json)
        # (les pointeurs d'instantanés `inst.at("/chain/...")` sont protégés dans `tout`).
        corps = re.sub(r"(?<![/\w])application/", "@@MEDIA@@/", seg)
        for f in fns:
            corps = appliquer(corps, f, True)
        return corps.replace("@@MEDIA@@/", "application/")
    # commentaire : identifiants composés, et {@link Xxx}
    for f in fns:
        corps = appliquer(seg, f, False)
        corps = re.sub(r"(\{@link(?:plain)?\s+)([A-Za-z_][A-Za-z0-9_]*)",
                       lambda m: m.group(1) + f(m.group(2)), corps)
        seg = corps
    return seg


def transformer_texte(texte, fns, sans_chaines=False):
    sortie, pos = [], 0
    for m in RE_SEGMENTS.finditer(texte):
        if m.start() > pos:
            sortie.append(renommer_segment("code", texte[pos:m.start()], fns, sans_chaines))
        s = m.group(0)
        kind = "comment" if s.startswith("//") or s.startswith("/*") else "string"
        if s.startswith("'"):
            sortie.append(s)
        else:
            sortie.append(renommer_segment(kind, s, fns, sans_chaines))
        pos = m.end()
    if pos < len(texte):
        sortie.append(renommer_segment("code", texte[pos:], fns, sans_chaines))
    return "".join(sortie)


def trouver_methode(texte, nom):
    """(début, fin) du corps de la méthode `nom` (accolades équilibrées, chaînes ignorées), ou None."""
    m = re.search(r"\b" + re.escape(nom) + r"\s*\([^)]*\)\s*(?:throws [\w., ]+)?\{", texte)
    if not m:
        return None
    i, prof = m.end(), 1
    while i < len(texte) and prof:
        c = texte[i]
        if c == '"':
            i += 1
            while texte[i] != '"':
                i += 2 if texte[i] == "\\" else 1
        elif c == "{":
            prof += 1
        elif c == "}":
            prof -= 1
        i += 1
    return m.start(), i


# --------------------------------------------------------------------------------------------------
# Alias de routes /chains
# --------------------------------------------------------------------------------------------------

RE_MAPPING_CLASSE = re.compile(r'@RequestMapping\(\{\s*"/api/v1/chains",\s*"/api/chains"\s*\}\)')
RE_MAPPING_METH = re.compile(r'@(Get|Post|Put|Delete|Patch)Mapping\("(/chains[^"]*)"\)')


def proteger_routes(texte):
    texte = RE_MAPPING_CLASSE.sub(
        '@RequestMapping({"/api/v1/@@APP@@s", "/api/@@APP@@s", "/api/v1/@@OLD@@s", "/api/@@OLD@@s"})', texte)
    texte = RE_MAPPING_METH.sub(lambda m: '@%sMapping({"%s", "%s"})' % (
        m.group(1), m.group(2).replace("/chains", "/@@APP@@s"), m.group(2).replace("/chains", "/@@OLD@@s")), texte)
    return texte


def restaurer_routes(texte):
    texte = texte.replace("@@APP@@s", "applications").replace("@@OLD@@s", "chains")
    return texte


# --------------------------------------------------------------------------------------------------
# Migration Flyway
# --------------------------------------------------------------------------------------------------

def classpath_maven(repo):
    sortie = Path(tempfile.mkdtemp()) / "cp.txt"
    r = subprocess.run(["mvn", "-o", "-q", "dependency:build-classpath", "-Dmdep.outputFile=" + str(sortie)],
                       cwd=repo, capture_output=True, text=True)
    if r.returncode == 0 and sortie.exists():
        return sortie.read_text().strip()
    m2 = Path.home() / ".m2" / "repository"
    jars = [str(p) for pat in ("com/h2database/h2/*/h2-*.jar", "org/flywaydb/flyway-core/*/flyway-core-*.jar")
            for p in sorted(m2.glob(pat)) if not p.name.endswith("sources.jar")]
    if len(jars) < 2:
        raise SystemExit("Classpath introuvable (mvn -o dependency:build-classpath a échoué et ~/.m2 n'a pas h2/flyway)")
    return os.pathsep.join(jars[-2:])


JAVA_SCHEMA = """
import java.sql.*;
import org.flywaydb.core.Flyway;
public class Schema {
    public static void main(String[] a) throws Exception {
        String url = "jdbc:h2:mem:renommage;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").locations("filesystem:" + a[0]).load().migrate();
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             ResultSet r = c.createStatement().executeQuery(
                "select 'T', table_name, '' from information_schema.tables where table_schema='PUBLIC' and table_type='BASE TABLE' "
              + "union all select 'C', table_name, column_name from information_schema.columns where table_schema='PUBLIC' "
              + "union all select 'I', table_name, index_name from information_schema.index_columns where table_schema='PUBLIC' "
              + "union all select 'K', table_name, constraint_name from information_schema.table_constraints where table_schema='PUBLIC' "
              + "order by 1,2,3")) {
            while (r.next()) System.out.println(r.getString(1) + "\\t" + r.getString(2).toLowerCase() + "\\t" + r.getString(3).toLowerCase());
        }
    }
}
"""


def schema_reel(repo, dossier_migrations):
    cp = classpath_maven(repo)
    with tempfile.TemporaryDirectory() as tmp:
        src = Path(tmp) / "Schema.java"
        src.write_text(JAVA_SCHEMA)
        r = subprocess.run(["java", "-cp", cp, str(src), str(dossier_migrations)], capture_output=True, text=True, cwd=tmp)
    if r.returncode != 0:
        raise SystemExit("Introspection du schéma impossible :\n" + r.stderr[-2000:])
    tables, colonnes, index, contraintes = [], [], [], []
    for ligne in r.stdout.splitlines():
        parts = ligne.split("\t")
        if len(parts) != 3:
            continue
        k, t, n = parts
        if t == "flyway_schema_history":
            continue
        if k == "T":
            tables.append(t)
        elif k == "C":
            colonnes.append((t, n))
        elif k == "I":
            index.append((t, n))
        elif k == "K":
            contraintes.append((t, n))
    return tables, colonnes, index, contraintes


def nom_sql_p1(n):
    return n.replace("application", "groupe") if "application" in n and "erreur_application" not in n else n


def nom_sql_p2(n):
    if "subchain" in n:
        return n
    if "chain_dependency" in n:
        n = n.replace("chain_dependency", "step_dependency")
    return n.replace("chain", "application")


def generer_migration(repo, version, rapport):
    dossier = repo / "src/main/resources/db/migration"
    tables, colonnes, index, contraintes = schema_reel(repo, dossier)
    texte_migrations = "\n".join(p.read_text() for p in sorted(dossier.glob("V*.sql")))
    noms_index = set(re.findall(r"CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)", texte_migrations, re.I))
    noms_contraintes = set(re.findall(r"CONSTRAINT\s+(\w+)", texte_migrations, re.I))
    L = ["-- Renommage interne (généré par scripts/renommer-chain-en-application.py).",
         "-- 1) ancienne « application » (regroupement) -> « groupe » ; 2) « chain » -> « application ».",
         "-- Aucun changement de comportement ; les anciennes migrations ne sont pas modifiées.", ""]
    # étiquette
    if ("chain", "groupe") in colonnes:
        L += ["-- 0) l'étiquette texte `chain.groupe` libère le mot « groupe »",
              "ALTER TABLE chain RENAME COLUMN groupe TO etiquette;", ""]
    # indexes / contraintes explicites existants (noms stables entre H2 et PostgreSQL)
    idx_exist = {n for _, n in index}
    ctr_exist = {n for _, n in contraintes}
    renommages_idx, renommages_ctr = [], []
    for t, n in sorted(set(index)):
        if n in noms_index and n in idx_exist and n not in ctr_exist and (("chain" in n or "application" in n) and "subchain" not in n):
            renommages_idx.append((n, nom_sql_p2(nom_sql_p1(n))))
    for t, n in sorted(set(contraintes)):
        if n in noms_contraintes and ("chain" in n or "application" in n) and "subchain" not in n:
            renommages_ctr.append((t, n, nom_sql_p2(nom_sql_p1(n))))
    # passe 1 : tables et colonnes
    L.append("-- 1) application -> groupe")
    t1 = {t: nom_sql_p1(t) for t in tables}
    for t in tables:
        for (tc, c) in colonnes:
            if tc == t and nom_sql_p1(c) != c:
                L.append("ALTER TABLE %s RENAME COLUMN %s TO %s;" % (t, c, nom_sql_p1(c)))
    for t in tables:
        if t1[t] != t:
            L.append("ALTER TABLE %s RENAME TO %s;" % (t, t1[t]))
    L.append("UPDATE audit_log SET target = 'groupe' || SUBSTRING(target, 12) WHERE target LIKE 'application %';")
    L.append("")
    # passe 2 : tables et colonnes (tables dans leur état après la passe 1)
    L.append("-- 2) chain -> application (chain_step -> application_step, chain_dependency -> step_dependency)")
    for t in tables:
        t_actuel = t1[t]
        for (tc, c) in colonnes:
            c1 = nom_sql_p1(c)
            if tc == t and nom_sql_p2(c1) != c1:
                L.append("ALTER TABLE %s RENAME COLUMN %s TO %s;" % (t_actuel, c1, nom_sql_p2(c1)))
    for t in tables:
        if nom_sql_p2(t1[t]) != t1[t]:
            L.append("ALTER TABLE %s RENAME TO %s;" % (t1[t], nom_sql_p2(t1[t])))
    L.append("UPDATE audit_log SET target = 'application' || SUBSTRING(target, 6) WHERE target LIKE 'chain %';")
    L.append("")
    # contraintes puis index
    if renommages_ctr or renommages_idx:
        L.append("-- noms d'index et de contraintes explicites")
        for t, a, b in renommages_ctr:
            tbl = nom_sql_p2(nom_sql_p1(t))
            L.append("ALTER TABLE %s RENAME CONSTRAINT %s TO %s;" % (tbl, a, b))
        for a, b in renommages_idx:
            L.append("ALTER INDEX %s RENAME TO %s;" % (a, b))
    sql = "\n".join(L) + "\n"
    chemin = dossier / ("V%d__renommage_application.sql" % version)
    return chemin, sql


def prochaine_version(repo):
    dossier = repo / "src/main/resources/db/migration"
    n = [int(m.group(1)) for p in dossier.glob("V*.sql") if (m := re.match(r"V(\d+)__", p.name))]
    return max(n) + 1


# --------------------------------------------------------------------------------------------------
# Programme principal
# --------------------------------------------------------------------------------------------------

def collecter(repo):
    for base in ("src/main/java", "src/test/java"):
        for p in sorted((repo / base).rglob("*.java")):
            yield p


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--repo", default=".", help="racine du backend (défaut : répertoire courant)")
    ap.add_argument("--front", help="racine du front Angular (APP0000-UI) : renommage séparé, optionnel")
    ap.add_argument("--dry-run", action="store_true", help="n'écrit rien, affiche le rapport")
    ap.add_argument("--rapport", help="fichier où écrire le rapport (en plus de la sortie standard)")
    ap.add_argument("--migration-version", type=int, help="numéro de la migration (défaut : dernier + 1)")
    ap.add_argument("--sans-migration", action="store_true", help="ne génère pas la migration Flyway")
    args = ap.parse_args()
    repo = Path(args.repo).resolve()
    rapport = []

    if args.front and not (repo / "pom.xml").exists():
        pass
    if (repo / "pom.xml").exists():
        sauter_backend = False
        chain = repo / "src/main/java/com/homelab/app/domain/Chain.java"
        groupe = repo / "src/main/java/com/homelab/app/domain/Groupe.java"
        if not chain.exists() and groupe.exists():
            rapport.append("Backend : renommage déjà appliqué (Groupe.java présent, Chain.java absent) : rien à faire.")
            sauter_backend = True
        elif not chain.exists():
            raise SystemExit("Chain.java introuvable : ce n'est pas l'arbre attendu (%s)" % repo)
        if not sauter_backend:
            backend(repo, args, rapport)
    elif not args.front:
        raise SystemExit("Pas de pom.xml dans %s : utiliser --repo" % repo)

    if args.front:
        from_front(Path(args.front).resolve(), args, rapport)

    texte = "\n".join(rapport)
    print(texte)
    if args.rapport:
        Path(args.rapport).write_text(texte + "\n")


def backend(repo, args, rapport):
    etiquette = "String groupe" in (repo / "src/main/java/com/homelab/app/domain/Chain.java").read_text()
    sorties = {}   # chemin relatif -> (nouveau chemin relatif, nouveau contenu)
    nb_fichiers_modifies = 0
    for p in collecter(repo):
        rel = str(p.relative_to(repo))
        original = p.read_text()
        if rel in FICHIERS_PROTEGES or p.name in FICHIERS_MIGRATION_ANCIEN_SCHEMA_ENTIER:
            sorties[rel] = (rel, original)
            continue
        fns_suite = [p1, p2]
        sans = p.name in FICHIERS_SANS_CHAINES
        fns_et = ([p0] if etiquette and utilise_etiquette(original) else [])

        def tout(texte):
            # import qualifié de la classe de démarrage Spring Boot (com.homelab.app.Application) : jamais renommé
            if re.search(r"^import com\.homelab\.app\.Application;", texte, re.M):
                # le fichier désigne la classe de démarrage : tout `Application` nu y est la classe Spring Boot
                texte = re.sub(r"(?<![\w.])Application\b", "@@DEMARRAGE@@", texte)
            texte = re.sub(r"com\.homelab\.app\.Application\b", "com.homelab.app.@@DEMARRAGE@@", texte)
            # pointeurs JSON lus dans un instantané immuable (clé « chain » conservée en base)
            texte = texte.replace('inst.at("/chain/', 'inst.at("/@@SNAP@@/')
            texte = tout_interne(texte)
            return texte.replace("@@DEMARRAGE@@", "Application").replace("@@SNAP@@", "chain")

        def tout_interne(texte):
            if fns_et:
                texte = transformer_texte(texte, fns_et, sans)
            texte = transformer_texte(texte, [p1], sans)
            if "FilterChain" in texte or "SecurityFilterChain" in texte:
                return texte  # chaîne de filtres servlet : vocabulaire du framework, pas le nôtre
            texte = proteger_routes(texte)
            texte = transformer_texte(texte, [p2], sans)
            return restaurer_routes(texte)

        gardees = METHODES_ANCIEN_SCHEMA.get(p.name)
        if p.name in FICHIERS_REGION_ANCIEN_SCHEMA:
            m = re.search(r'\.target\("\d+"\)[^\n]*\n', original)
            fin = original.find(".migrate()", m.end()) if m else -1
            if m and fin > 0:
                debut_fin = original.rfind("\n", 0, fin) + 1
                avant, garde, apres = original[:m.end()], original[m.end():debut_fin], original[debut_fin:]
                nouveau = tout(avant) + garde + tout(apres)
                gardees = None
            else:
                nouveau = tout(original)
        elif gardees:
            texte = original
            marques = {}
            for i, nom in enumerate(gardees):
                bornes = trouver_methode(texte, nom)
                if bornes:
                    marque = "/*@@GARDE%d@@*/" % i
                    marques[marque] = texte[bornes[0]:bornes[1]]
                    texte = texte[:bornes[0]] + marque + texte[bornes[1]:]
            nouveau = tout(texte)
            for marque, bloc in marques.items():
                nouveau = nouveau.replace(marque, bloc)
        else:
            nouveau = tout(original)
        # nouveau chemin (nom de classe)
        stem = p.stem
        nstem = renommer_nom(stem)
        # fichiers dont le nom de classe n'est pas protégé en passe 2 mais l'est en passe 1 :
        nrel = str(p.parent.relative_to(repo) / (nstem + ".java"))
        nouveau = importer_application_du_domaine(nouveau)
        sorties[rel] = (nrel, nouveau)
        if nouveau != original or nrel != rel:
            nb_fichiers_modifies += 1
    # collisions
    cibles = {}
    for rel, (nrel, _) in sorties.items():
        if nrel in cibles and cibles[nrel] != rel:
            raise SystemExit("Collision de fichiers : %s et %s -> %s" % (cibles[nrel], rel, nrel))
        cibles[nrel] = rel
    renommes = [(r, n) for r, (n, _) in sorties.items() if r != n]
    rapport.append("Backend : %d fichiers Java modifiés, dont %d renommés." % (nb_fichiers_modifies, len(renommes)))
    for r, n in renommes:
        rapport.append("  %s -> %s" % (Path(r).name, Path(n).name))

    version = args.migration_version or prochaine_version(repo)
    migration = None
    if not args.sans_migration:
        migration = generer_migration(repo, version, rapport)
        rapport.append("Migration : %s (%d lignes)" % (migration[0].relative_to(repo), migration[1].count("\n")))
    if args.dry_run:
        rapport.append("--dry-run : aucune écriture.")
        return
    # écriture : suppression des anciens, création des nouveaux
    for rel, (nrel, contenu) in sorties.items():
        if rel != nrel:
            (repo / rel).unlink()
    for rel, (nrel, contenu) in sorties.items():
        dest = repo / nrel
        dest.parent.mkdir(parents=True, exist_ok=True)
        if not dest.exists() or dest.read_text() != contenu:
            dest.write_text(contenu)
    if migration:
        migration[0].write_text(migration[1])
    rapport.append("À contrôler à la main : voir docs/RENOMMAGE-APPLICATION.md (messages, snapshots, SQL natif, tests de migration).")


def importer_application_du_domaine(texte):
    """Dans le paquet com.homelab.app (tests), la classe de démarrage `Application` masquerait l'entité importée
    par joker : l'import doit être explicite (il l'était déjà pour l'ancienne entité)."""
    if not re.search(r"^package com\.homelab\.app;", texte, re.M):
        return texte
    code = re.sub(r'"(?:\\.|[^"\\\n])*"|//[^\n]*', "", texte)
    if not re.search(r"(?<![\w.])Application(?![\w])", code):
        return texte
    if re.search(r"^import com\.homelab\.app\.domain\.Application;", texte, re.M):
        return texte
    imports = list(re.finditer(r"^import [^\n]+;\n", texte, re.M))
    ligne = "import com.homelab.app.domain.Application;\n"
    if imports:
        fin = imports[0].start()
        return texte[:fin] + ligne + texte[fin:]
    m = re.search(r"^package [^\n]+;\n", texte, re.M)
    return texte[:m.end()] + "\n" + ligne + texte[m.end():]


def utilise_etiquette(texte):
    return bool(re.search(r"\b(getGroupe|setGroupe)\b|String groupe\b|\"groupe\"|\$\.groupe|\\\"groupe\\\"|c\.groupe|select name, groupe", texte))


# --------------------------------------------------------------------------------------------------
# Front Angular
# --------------------------------------------------------------------------------------------------

def from_front(front, args, rapport):
    src = front / "src" / "app"
    if not src.is_dir():
        raise SystemExit("src/app introuvable dans %s" % front)
    n = 0
    sorties = {}
    for p in sorted(src.rglob("*")):
        if p.is_dir() or p.suffix not in (".ts", ".html", ".scss", ".css"):
            continue
        original = p.read_text()
        nouveau = transformer_front(original, p.suffix)
        nom = renommer_nom_fichier_front(p.name)
        sorties[p] = (p.with_name(nom), nouveau)
        if nouveau != original or nom != p.name:
            n += 1
    rapport.append("Front : %d fichiers modifiés ou renommés." % n)
    if args.dry_run:
        rapport.append("--dry-run : aucune écriture (front).")
        return
    for p, (dest, contenu) in sorties.items():
        if dest != p:
            p.unlink()
    for p, (dest, contenu) in sorties.items():
        dest.parent.mkdir(parents=True, exist_ok=True)
        if not dest.exists() or dest.read_text() != contenu:
            dest.write_text(contenu)


def p1_front(tok):
    if tok in ("ApplicationRef", "ApplicationConfig", "ApplicationInitStatus") or tok.startswith("Application") and tok.endswith(("Ref", "Config")):
        return tok
    return p1(tok)


def transformer_front(texte, suffixe):
    texte = appliquer(texte, p1_front, True)
    texte = texte.replace("/chains", "/@@APP@@s")
    texte = appliquer(texte, p2, True)
    return texte.replace("@@APP@@s", "applications")


def renommer_nom_fichier_front(nom):
    base = nom
    base = base.replace("application", "groupe").replace("chain", "application")
    return base


if __name__ == "__main__":
    main()
