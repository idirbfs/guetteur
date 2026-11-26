-- Un run qui n'a pas pu réserver : WAITING (ou déjà en attente) -> PENDING avec le motif, inscrit dans l'attente de la
-- ressource bloquante au rang donné. Il n'entre dans aucune file de prêts. Faux si le run est ailleurs (en file, terminé).
-- KEYS[1] = hash du run, KEYS[2] = flux des événements
-- ARGV[1] = id de la ressource, ARGV[2] = score ('' = rang mémorisé), ARGV[3] = motif, ARGV[4] = id de production, ARGV[5] = id du run
-- Retour : 1 si fait, 0 sinon.
local statut = redis.call('HGET', KEYS[1], 'statut')
local ancienne = redis.call('HGET', KEYS[1], 'attenteRessource')
local enAttente = ancienne and ancienne ~= ''
if statut ~= 'WAITING' and not (statut == 'PENDING' and enAttente) then
  return 0
end
local score = ARGV[2]
if score == '' then
  score = redis.call('HGET', KEYS[1], 'scorePret') or '0'
end
local membre = ARGV[4] .. ':' .. ARGV[5]
if enAttente then
  redis.call('ZREM', 'app0000:attenteRessource:' .. ancienne, membre)
  redis.call('ZREM', 'app0000:aReserver', membre)
end
redis.call('HSET', KEYS[1], 'statut', 'PENDING', 'motif', ARGV[3], 'scorePret', score, 'attenteRessource', ARGV[1])
redis.call('ZADD', 'app0000:attenteRessource:' .. ARGV[1], score, membre)
-- ressources dont ce shard a des attendants (le réveil réparti ne parcourt que celles-ci, sans balayage de clés)
redis.call('SADD', 'app0000:ressourcesEnAttente', ARGV[1])
if statut == 'WAITING' then
  redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[4], 'run', ARGV[5], 'statut', 'PENDING')
end
return 1
