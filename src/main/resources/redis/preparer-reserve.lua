-- Script 2 de la réservation : le run, qui détient ses jetons, passe PENDING et entre dans la file de prêts de son type.
-- Il sort des attentes (ressource bloquante, retries à réserver) et son motif est effacé. Refus (rien n'est modifié) si le run
-- ne détient pas ses jetons ou n'est ni WAITING ni en attente de ressource : l'appelant compense (liberer-ressources.lua).
-- KEYS[1] = hash du run, KEYS[2] = flux des événements
-- ARGV[1] = score ('' = rang mémorisé), ARGV[2] = maintenant (ms), ARGV[3] = id de production, ARGV[4] = id du run
-- Retour : 1 si fait, 0 sinon.
local jetons = redis.call('HGET', KEYS[1], 'ressources')
if not jetons or jetons == '' then
  return 0
end
local statut = redis.call('HGET', KEYS[1], 'statut')
local attente = redis.call('HGET', KEYS[1], 'attenteRessource')
local enAttente = attente and attente ~= ''
if statut ~= 'WAITING' and not (statut == 'PENDING' and enAttente) then
  return 0
end
local score = ARGV[1]
if score == '' then
  score = redis.call('HGET', KEYS[1], 'scorePret') or '0'
end
local membre = ARGV[3] .. ':' .. ARGV[4]
if enAttente then
  redis.call('ZREM', 'app0000:attenteRessource:' .. attente, membre)
  redis.call('ZREM', 'app0000:aReserver', membre)
  redis.call('HDEL', KEYS[1], 'attenteRessource')
end
local type = redis.call('HGET', KEYS[1], 'type')
redis.call('HSET', KEYS[1], 'statut', 'PENDING', 'pretLe', ARGV[2], 'scorePret', score, 'motif', '')
redis.call('ZADD', 'app0000:pret:' .. type, score, membre)
if statut == 'WAITING' then
  redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[3], 'run', ARGV[4], 'statut', 'PENDING')
end
return 1
