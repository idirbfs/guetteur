-- Clôture d'une production : DONE_OK / DONE_KO seulement si plus aucun run n'est WAITING, PENDING, RUNNING ni HELD (lus dans
-- le script : un run remis en attente par un opérateur empêche la clôture) et si la production n'est pas déjà close.
-- Retirée des actives, des actives de sa chaîne et des productions à évaluer ; ajoutée au flux d'archivage. Les productions
-- qui attendent une production de cette chaîne pour cette date (index app0000:dependantes:<chaîne>:<date>, barrière des liens)
-- sont réinscrites parmi les productions à évaluer (score 0) et l'index est supprimé.
-- KEYS[1] = hash de la production, KEYS[2] = set des runs, KEYS[3] = zset des productions actives,
-- KEYS[4] = zset des productions à évaluer, KEYS[5] = flux d'archivage,
-- KEYS[6] = attendants de la production (sous-chaîne), KEYS[7] = filles à conclure : la production est ajoutée à KEYS[7]
-- si des runs SUB_CHAIN l'attendent
-- ARGV[1] = statut cible, ARGV[2] = fin (ISO-8601), ARGV[3] = id de production,
-- ARGV[4] = nombre de shards N (facultatif, 1 par défaut) : avec N > 1, une dépendante d'un AUTRE shard (id mod N différent
-- de celui de la production close) n'est pas inscrite ici mais dans app0000:aNotifier (relais sortant, RelaisBarriere) ;
-- une dépendante du même shard reste inscrite directement. aNotifier est un hash (dépendante -> compteur de
-- notifications) : l'acquittement du relais est conditionnel au compteur lu (acquitter-notification.lua), une clôture qui tombe
-- entre la lecture et l'acquittement n'est donc jamais effacée
-- Retour : 1 si close, 0 sinon.
local statut = redis.call('HGET', KEYS[1], 'statut')
if statut ~= 'PENDING' and statut ~= 'RUNNING' then
  return 0
end
for _, id in ipairs(redis.call('SMEMBERS', KEYS[2])) do
  local st = redis.call('HGET', 'app0000:{p' .. ARGV[3] .. '}:run:' .. id, 'statut')
  if st == 'WAITING' or st == 'PENDING' or st == 'RUNNING' or st == 'HELD' then
    return 0
  end
end
redis.call('HSET', KEYS[1], 'statut', ARGV[1], 'fin', ARGV[2])
redis.call('SREM', 'app0000:chaine:' .. redis.call('HGET', KEYS[1], 'chaine') .. ':actives', ARGV[3])
redis.call('ZREM', KEYS[3], ARGV[3])
redis.call('ZREM', KEYS[4], ARGV[3])
redis.call('XADD', KEYS[5], '*', 'production', ARGV[3])
local dependantes = 'app0000:dependantes:' .. redis.call('HGET', KEYS[1], 'chaine') .. ':' .. redis.call('HGET', KEYS[1], 'date')
local n = tonumber(ARGV[4]) or 1
local moi = tonumber(ARGV[3]) % n
for _, id in ipairs(redis.call('SMEMBERS', dependantes)) do
  if n > 1 and tonumber(id) % n ~= moi then
    redis.call('HINCRBY', 'app0000:aNotifier', id, 1)
  else
    redis.call('ZADD', KEYS[4], 0, id)
  end
end
redis.call('DEL', dependantes)
if redis.call('SCARD', KEYS[6]) > 0 then
  redis.call('SADD', KEYS[7], ARGV[3])
end
return 1
