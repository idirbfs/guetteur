-- Réservation des jetons sur le COORDINATEUR (étape 1 de la réservation répartie entre shards) : tout ou rien, atomique.
-- Le coordinateur ne connaît ni le run ni son état (ils vivent sur le shard du run) : l'idempotence est par (run, tentative)
-- grâce à l'index jetons:<run> qui liste aussi ce qui est détenu (la libération n'a donc pas besoin du hash du run).
-- Un index d'une AUTRE tentative est un reste (libération manquée) : ses jetons sont rendus avant de reprendre.
-- Capacité, quantité et TTL viennent de l'appelant (postgres) ; les ressources arrivent par id croissant (ordre stable).
-- KEYS[1] = index jetons:<run>
-- ARGV[1] = id de production, ARGV[2] = id du run, ARGV[3] = tentative, ARGV[4] = maintenant (ms), ARGV[5] = shard du run,
-- puis par ressource :
-- id, quantité, capacité, ttl (ms)
-- Retour : {1} réservé (ou déjà détenu) ; {0, id, utilisé, capacité} refusé (première ressource qui manque).
local champ = ARGV[1] .. ':' .. ARGV[2]
local existant = redis.call('HGET', KEYS[1], 't')
if existant then
  if existant == ARGV[3] then
    return {1, 0, 0, 0}
  end
  local liste = redis.call('HGET', KEYS[1], 'l') or ''
  for id in string.gmatch(liste, '(%d+):%d+') do
    local cle = 'app0000:ressource:' .. id
    local jeton = redis.call('HGET', cle, champ)
    if jeton then
      redis.call('HDEL', cle, champ)
      redis.call('HINCRBY', cle, 'u', -tonumber(string.match(jeton, '^(%d+)|')))
      redis.call('SADD', 'app0000:ressourcesLiberees', id)
    redis.call('HINCRBY', 'app0000:versionsRessources', id, 1)
    end
  end
  redis.call('ZREM', 'app0000:jetonsActifs:' .. (redis.call('HGET', KEYS[1], 's') or ''), champ)
  redis.call('DEL', KEYS[1])
  redis.call('INCR', 'app0000:versionLiberations')
end
for i = 6, #ARGV, 4 do
  local utilise = tonumber(redis.call('HGET', 'app0000:ressource:' .. ARGV[i], 'u') or '0')
  if utilise + tonumber(ARGV[i + 1]) > tonumber(ARGV[i + 2]) then
    return {0, tonumber(ARGV[i]), utilise, tonumber(ARGV[i + 2])}
  end
end
if #ARGV < 6 then
  return {1, 0, 0, 0}
end
local liste = {}
local ttlMin = nil
for i = 6, #ARGV, 4 do
  local cle = 'app0000:ressource:' .. ARGV[i]
  redis.call('HINCRBY', cle, 'u', tonumber(ARGV[i + 1]))
  redis.call('HSET', cle, champ, ARGV[i + 1] .. '|' .. ARGV[4] .. '|' .. ARGV[i + 3])
  liste[#liste + 1] = ARGV[i] .. ':' .. ARGV[i + 1]
  local ttl = tonumber(ARGV[i + 3])
  if not ttlMin or ttl < ttlMin then ttlMin = ttl end
end
redis.call('HSET', KEYS[1], 's', ARGV[5], 'p', ARGV[1], 't', ARGV[3], 'a', ARGV[4], 'ttl', tostring(ttlMin), 'l', table.concat(liste, ','))
-- file d'examen du balayage : un ensemble trié PAR SHARD du run, score = prochain examen (d'abord l'instant de réservation)
redis.call('ZADD', 'app0000:jetonsActifs:' .. ARGV[5], ARGV[4], champ)
return {1, 0, 0, 0}
