-- V17 : résultat de la dernière vérification externe d'une proposition (adresses HTTP, connexions, Kubernetes, agents) :
-- liste JSON de contrôles (jamais de secret) et date. La publication refait toujours la vérification : ce résultat n'est
-- qu'un affichage pour le titulaire du droit MEP.
ALTER TABLE chain_proposal ADD COLUMN checks TEXT;
ALTER TABLE chain_proposal ADD COLUMN checked_at TIMESTAMP WITH TIME ZONE;
