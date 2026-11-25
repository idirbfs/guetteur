-- Étape 2 de la réservation répartie, sur le SHARD du run : marque le run « ressources réservées » (champs ressources et
-- avecRessources, comme la fin de reserver-ressources.lua) s'il est WAITING ou en attente de ressource. Idempotent : un run déjà
-- marqué réussit. Faux (rien écrit) si le run est ailleurs ou terminé : l'appelant rend alors les jetons du coordinateur.
-- KEYS[1] = hash du run
-- Retour : 1 si le run est marqué, 0 sinon.
local jetons = redis.call('HGET', KEYS[1], 'ressources')
if jetons and jetons ~= '' then
  return 1
end
local statut = redis.call('HGET', KEYS[1], 'statut')
local attente = redis.call('HGET', KEYS[1], 'attenteRessource')
if statut == 'WAITING' or (statut == 'PENDING' and attente and attente ~= '') then
  redis.call('HSET', KEYS[1], 'ressources', 'coordinateur', 'avecRessources', '1')
  return 1
end
return 0
