-- PENDING -> RUNNING d'un run pris (jeton identique) : tentative + 1, début, instance déduite du jeton, retard, jeton consommé.
-- KEYS[1] = hash du run, KEYS[2] = flux des événements, KEYS[3] = hash run -> production (runs RUNNING)
-- ARGV[1] = jeton, ARGV[2] = maintenant (ms), ARGV[3] = maintenant (ISO-8601), ARGV[4] = id de production, ARGV[5] = id du run
-- Retour : {1, retardMs} si démarré, {0} si perdu (statut ou jeton différent).
if redis.call('HGET', KEYS[1], 'statut') ~= 'PENDING' or redis.call('HGET', KEYS[1], 'jeton') ~= ARGV[1] then
  return {0}
end
local tentative = tonumber(redis.call('HGET', KEYS[1], 'tentative') or '0') + 1
local pret = tonumber(redis.call('HGET', KEYS[1], 'pretLe') or ARGV[2])
local retard = tonumber(ARGV[2]) - pret
if retard < 0 then
  retard = 0
end
local instance = string.match(ARGV[1], '^(.*):[^:]*$')
redis.call('HSET', KEYS[1], 'statut', 'RUNNING', 'tentative', tentative, 'debut', ARGV[3], 'instance', instance,
  'retardMs', retard)
redis.call('HDEL', KEYS[1], 'jeton')
redis.call('HSET', KEYS[3], ARGV[5], ARGV[4])
redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[4], 'run', ARGV[5], 'statut', 'RUNNING')
return {1, retard}
