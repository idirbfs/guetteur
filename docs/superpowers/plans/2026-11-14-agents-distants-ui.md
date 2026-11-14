# Agents d'exécution distants — plan UI (`nodejs/APP0000-UI`)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** une page « Agents » temps réel (état coloré, version, suspension, jeton), le type de job `AGENT` dans le formulaire de job, et les mentions « agent injoignable / suspendu » dans le graphe d'exploitation.

**Architecture :** mêmes patrons que les pages existantes (`pages/connexions.ts`, `job-payload-form.ts` + un codec `payload-*.ts`, `temps-reel.ts`). L'état d'un agent est calculé par le back (`AgentView.etat`) ; l'UI ne fait qu'afficher et rafraîchir sur `AGENT_UPDATED`.

**Tech Stack :** Angular 21 (composants autonomes, signaux), Vitest (`npx ng test --watch=false`, Node 20 : `~/.nvm/versions/node/v20.20.2/bin`).

**Spec :** `docs/superpowers/specs/2026-11-14-agents-distants-design.md` du dépôt back (§8.3, §9). API : Task 2 et 3 de `2026-11-14-agents-distants-back.md`.

## Global Constraints

- Partir de `origin/main` du front dans un worktree `~/git/APP0000-UI-wt-agents`, branche `feat/agents`.
- Libellés et pastilles exactement : 🟢 « En ligne », 🟠 « À surveiller », 🔴 « Hors ligne », 🔴 « Incompatible », 🔵 « Suspendu », ⚪ « Jamais vu » (enum back `EN_LIGNE, A_SURVEILLER, HORS_LIGNE, INCOMPATIBLE, SUSPENDU, JAMAIS_VU`). La couleur ne porte jamais l'état seule : libellé visible et `aria-label`.
- Compteurs en tête : « N en ligne · N hors ligne · N à mettre à jour ».
- Le jeton n'est affiché **qu'une fois** (réponse de création / régénération), jamais stocké (ni localStorage, ni état de route).
- Dernier contact en relatif (« il y a 2 s », « il y a 2 h »), rafraîchi chaque seconde sans requête.
- Pas de rafraîchissement périodique de l'API : relire `GET /agents` sur `AGENT_UPDATED` (regroupé à 250 ms).

## Review Focus

1. Création d'un agent puis navigation : le jeton n'apparaît plus nulle part (ni DOM, ni stockage) — Task 2.
2. Agent hors ligne depuis des heures : la ligne reste rouge, « il y a 3 h », et le nombre de runs en attente de retour est visible — Task 2.
3. Job `AGENT` sans agent choisi ou avec un chemin relatif : l'enregistrement est bloqué avec un message, avant l'appel API — Task 3.
4. Liste de 200 agents : le sélecteur d'agent du job filtre à la saisie (même composant de recherche que les autres sélecteurs) — Task 3.
5. Run `RUNNING` d'un agent passé hors ligne pendant qu'on regarde le graphe : la mention « agent injoignable » apparaît sans recharger — Task 4.

---

### Task 1 : Modèles, API, temps réel

**Files :** Modify `src/app/models.ts` (`JobType` + `'AGENT'` ; `Job.agentId?: number | null` ; `EtatAgent` ; `Agent` = `AgentView` du back ; `AgentDetail`), `src/app/api.ts` (`agents()`, `agent(id)`, `creerAgent(req)`, `modifierAgent(id, req)`, `suspendreAgent(id)`, `reprendreAgent(id)`, `regenererJetonAgent(id)`, `supprimerAgent(id)`), `src/app/temps-reel.ts` (type `AGENT_UPDATED` avec `agentId`) ; Test : `api.spec.ts`, `temps-reel.spec.ts`.

- [ ] Tests rouges : chaque méthode appelle la bonne URL `/api/v1/agents…` et le bon verbe ; `temps-reel` émet `AGENT_UPDATED`. Puis implémenter, tests verts, commit `feat(agents): modèles, API et événement temps réel`.

### Task 2 : Page Agents

**Files :** Create `src/app/pages/agents.ts` (+ `agents.spec.ts`), `src/app/pages/agent-etat.ts` (pastille + libellé, fonction `libelleEtat(e: EtatAgent): string`), `src/app/pages/agent-creation.ts` (dialogue : nom, description, runs max ⇒ affiche le jeton une fois, avec la ligne `agent.nom=…`, le chemin du fichier de jeton et la commande `sudo ./installer.sh app0000-agent.jar`) ; Modify `src/app/app.routes.ts` (`{ path: 'agents', loadComponent: … }`), `src/app/menu/rubriques.ts` (entrée « Agents ») .

- [ ] Tests rouges : `unePastilleEtUnLibelleParEtat` (6 états), `compteursEnTete`, `dernierContactRelatifSeMetAJour` (horloge simulée), `horsLigneAfficheLesRunsEnAttente`, `suspendreAppelleLApiEtLaLigneDevientSuspendue`, `leJetonNestAfficheQuALaCreation` (Review Focus 1 : après fermeture du dialogue, `document.body.innerHTML` et `localStorage` ne contiennent pas le jeton), `agentUpdatedRelitLaListe`, `detailAfficheRunsEnCoursEtRecents` ; implémenter ; tests verts ; commit `feat(agents): page Agents temps réel`.

### Task 3 : Job de type AGENT

**Files :** Create `src/app/payload-agent.ts` (codec `{script, args}` comme `payload-sftp.ts`) ; Modify `src/app/job-payload-form.ts` (type `AGENT` : sélecteur d'agent avec recherche, chemin du script, arguments un par ligne), `src/app/pages/jobs.ts` (envoi de `agentId`), formulaire de job de l'éditeur de conception (même champ) ; Test : `payload-codecs.spec.ts`, `job-payload-form.spec.ts`.

- [ ] Tests rouges : `codecAgentAllerRetour`, `cheminRelatifBloqueLEnregistrement` et `agentObligatoire` (Review Focus 3), `selecteurDAgentFiltreALaSaisie` (Review Focus 4), `lAgentChoisiPartDansAgentId` ; implémenter ; tests verts ; commit `feat(agents): type de job AGENT dans les formulaires`.

### Task 4 : Mentions dans le graphe d'exploitation

**Files :** Modify `src/app/graph/` (nœud de run) et `src/app/pages/production.ts` (charge les agents une fois, se met à jour sur `AGENT_UPDATED`) ; Test : spec du nœud.

- [ ] Tests rouges : `runRunningDAgentHorsLigneAfficheAgentInjoignable`, `runPendingDAgentSuspenduAfficheAgentSuspendu`, `mentionApparaitSurAgentUpdated` (Review Focus 5) ; implémenter ; `npx ng test --watch=false` et `npx ng build` verts ; commit `feat(agents): mentions agent injoignable ou suspendu dans le graphe` ; pousser, ouvrir la PR Gitea (après celle du back).
