-- WAITING -> PENDING d'un run prêt, mis dans la file de prêts de son type (app0000:pret:<type>).
-- Pose pretLe (ms, début de l'attente du démarrage) et scorePret (pour une remise dans la même position).
-- KEYS[1] = hash du run, KEYS[2] = flux des événements
-- ARGV[1] = score, ARGV[2] = maintenant (ms), ARGV[3] = id de production, ARGV[4] = id du run
-- Retour : 1 si fait, 0 si le run n'est plus WAITING (ou absent).
if redis.call('HGET', KEYS[1], 'statut') ~= 'WAITING' then
  return 0
end
local type = redis.call('HGET', KEYS[1], 'type')
redis.call('HSET', KEYS[1], 'statut', 'PENDING', 'pretLe', ARGV[2], 'scorePret', ARGV[1])
redis.call('ZADD', 'app0000:pret:' .. type, ARGV[1], ARGV[3] .. ':' .. ARGV[4])
redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[3], 'run', ARGV[4], 'statut', 'PENDING')
return 1
