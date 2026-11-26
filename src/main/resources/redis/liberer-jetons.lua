-- Rend les jetons d'un run sur le COORDINATEUR, d'après l'index jetons:<run> (aucun hash de run nécessaire). Idempotent :
-- sans index, ne fait rien. Chaque libération réelle incrémente la version de libération (réveil des shards) et signale les
-- ressources rendues.
-- KEYS[1] = index jetons:<run> ; ARGV[1] = id du run
-- Retour : nombre de ressources rendues.
local prod = redis.call('HGET', KEYS[1], 'p')
if not prod then
  return 0
end
local champ = prod .. ':' .. ARGV[1]
local liste = redis.call('HGET', KEYS[1], 'l') or ''
local rendues = 0
for id in string.gmatch(liste, '(%d+):%d+') do
  local cle = 'app0000:ressource:' .. id
  local jeton = redis.call('HGET', cle, champ)
  if jeton then
    redis.call('HDEL', cle, champ)
    redis.call('HINCRBY', cle, 'u', -tonumber(string.match(jeton, '^(%d+)|')))
    redis.call('SADD', 'app0000:ressourcesLiberees', id)
    redis.call('HINCRBY', 'app0000:versionsRessources', id, 1)
    rendues = rendues + 1
  end
end
redis.call('ZREM', 'app0000:jetonsActifs:' .. (redis.call('HGET', KEYS[1], 's') or ''), champ)
redis.call('DEL', KEYS[1])
redis.call('INCR', 'app0000:versionLiberations')
return rendues
