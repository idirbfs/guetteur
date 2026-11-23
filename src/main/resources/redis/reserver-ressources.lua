-- Script 1 de la réservation des ressources d'un run : prend TOUS les jetons ou aucun (tout ou rien, atomique).
-- Idempotent : un run qui détient déjà ses jetons (champ ressources) réussit sans rien reprendre. Un run qui n'est ni WAITING
-- ni en attente de ressource (champ attenteRessource) est refusé : jamais de jeton pour un run mort ou déjà lancé.
-- Capacité, quantité et TTL viennent de l'appelant (configuration postgres) : rien n'est configuré dans Redis.
-- KEYS[1] = hash du run
-- ARGV[1] = id de production, ARGV[2] = id du run, ARGV[3] = maintenant (ms), puis par ressource, par id croissant :
-- id, quantité, capacité, ttl (ms)
-- Retour : {1} réservé ; {0, id, utilisé, capacité} refusé (première ressource qui manque) ; {-1} run non éligible.
local jetons = redis.call('HGET', KEYS[1], 'ressources')
if jetons and jetons ~= '' then
  return {1, 0, 0, 0}
end
local statut = redis.call('HGET', KEYS[1], 'statut')
local attente = redis.call('HGET', KEYS[1], 'attenteRessource')
if statut ~= 'WAITING' and not (statut == 'PENDING' and attente and attente ~= '') then
  return {-1, 0, 0, 0}
end
for i = 4, #ARGV, 4 do
  local utilise = tonumber(redis.call('HGET', 'app0000:ressource:' .. ARGV[i], 'u') or '0')
  if utilise + tonumber(ARGV[i + 1]) > tonumber(ARGV[i + 2]) then
    return {0, tonumber(ARGV[i]), utilise, tonumber(ARGV[i + 2])}
  end
end
local champ = ARGV[1] .. ':' .. ARGV[2]
local liste = {}
for i = 4, #ARGV, 4 do
  local cle = 'app0000:ressource:' .. ARGV[i]
  redis.call('HINCRBY', cle, 'u', tonumber(ARGV[i + 1]))
  redis.call('HSET', cle, champ, ARGV[i + 1] .. '|' .. ARGV[3] .. '|' .. ARGV[i + 3])
  redis.call('SADD', 'app0000:ressourcesActives', ARGV[i])
  liste[#liste + 1] = ARGV[i] .. ':' .. ARGV[i + 1]
end
-- '-' = aucune ressource (job devenu sans ressource) : le run est tout de même marqué « réservé »
redis.call('HSET', KEYS[1], 'ressources', #liste > 0 and table.concat(liste, ',') or '-', 'avecRessources', '1')
return {1, 0, 0, 0}
