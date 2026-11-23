-- RUNNING -> PENDING d'un run de cette instance : tentative - 1, début et instance effacés, remis dans sa file à son rang
-- d'origine (scorePret), compteur K8S rendu.
-- KEYS[1] = hash du run, KEYS[2] = flux des événements, KEYS[3] = compteur global K8S, KEYS[4] = hash run -> production
-- ARGV[1] = instance, ARGV[2] = id de production, ARGV[3] = id du run
-- Retour : 1 si remis, 0 sinon (plus RUNNING, ou à une autre instance).
if redis.call('HGET', KEYS[1], 'statut') ~= 'RUNNING' or redis.call('HGET', KEYS[1], 'instance') ~= ARGV[1] then
  return 0
end
local tentative = tonumber(redis.call('HGET', KEYS[1], 'tentative') or '1') - 1
if tentative < 0 then
  tentative = 0
end
local type = redis.call('HGET', KEYS[1], 'type')
redis.call('HSET', KEYS[1], 'statut', 'PENDING', 'tentative', tentative, 'debut', '', 'instance', '')
redis.call('HDEL', KEYS[1], 'retardMs')
redis.call('HDEL', KEYS[4], ARGV[3])
redis.call('SREM', 'app0000:enCours:' .. ARGV[1], ARGV[2] .. ':' .. ARGV[3]) -- sort de l'index des runs en cours
redis.call('ZADD', 'app0000:pret:' .. type, redis.call('HGET', KEYS[1], 'scorePret') or '0', ARGV[2] .. ':' .. ARGV[3])
if type == 'K8S_JOB' and tonumber(redis.call('GET', KEYS[3]) or '0') > 0 then
  redis.call('DECR', KEYS[3])
end
redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[2], 'run', ARGV[3], 'statut', 'PENDING')
return 1
