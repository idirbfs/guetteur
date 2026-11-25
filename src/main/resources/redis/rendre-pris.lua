-- Reprise des jetons d'un run sur son SHARD (balayage réparti, spec 5.4 bis), en deux temps :
--   'decider'  : classe le run d'après l'index des jetons lu sur le coordinateur.
--   'remettre' : étape 3, APRÈS la libération des jetons : le run repart en attente de réservation (aReserver).
-- Ordre imposé : (1) decider (retire le run de pret:<type> et pose le marqueur jetonsARendre : un prendre ne le verra plus),
-- (2) libération sur le coordinateur, (3) remettre. Le marqueur permet de reprendre à l'étape 2 après une interruption.
-- KEYS[1] = hash du run
-- ARGV[1] = mode, ARGV[2] = id de production, ARGV[3] = id du run, ARGV[4] = maintenant (ms),
-- puis pour 'decider' : ARGV[5] = acquis (ms), ARGV[6] = ttl (ms)
-- Retour : 'decider' : 0 garder ; 1 libérer seulement (run terminal, absent, retry, WAITING périmé) ;
--          2 libérer puis remettre (PENDING périmé non pris, ou marqueur déjà posé). 'remettre' : 1 si remis en attente.
local membre = ARGV[2] .. ':' .. ARGV[3]
if ARGV[1] == 'remettre' then
  -- le marqueur est aussi inscrit dans l'ensemble du shard jetonsARendre (le balayage le parcourt : la libération sur le
  -- coordinateur supprime l'index des jetons, sans cet ensemble plus rien ne reviendrait vers un run marqué)
  redis.call('SREM', 'app0000:jetonsARendre', membre)
  if redis.call('HGET', KEYS[1], 'jetonsARendre') ~= '1' then
    return 0
  end
  redis.call('HDEL', KEYS[1], 'jetonsARendre', 'ressources')
  if redis.call('HGET', KEYS[1], 'statut') == 'PENDING' then
    redis.call('HSET', KEYS[1], 'attenteRessource', '0', 'motif', 'en attente de la réservation des ressources')
    redis.call('ZADD', 'app0000:aReserver', ARGV[4], membre)
    return 1
  end
  return 0
end
local statut = redis.call('HGET', KEYS[1], 'statut')
if not statut or statut == 'DONE_OK' or statut == 'DONE_KO' or statut == 'SKIPPED' or statut == 'ABORTED' then
  return 1
end
local perime = tonumber(ARGV[4]) - tonumber(ARGV[5]) > tonumber(ARGV[6])
if statut == 'PENDING' then
  local retry = redis.call('HGET', KEYS[1], 'prochainEssai')
  if retry and retry ~= '' then
    return 1
  end
  if redis.call('HGET', KEYS[1], 'jetonsARendre') == '1' then
    return 2
  end
  if perime and not redis.call('ZSCORE', 'app0000:prises', membre) then
    local type = redis.call('HGET', KEYS[1], 'type')
    redis.call('ZREM', 'app0000:pret:' .. type, membre)
    local att = redis.call('HGET', KEYS[1], 'attenteRessource')
    if att and att ~= '' then
      redis.call('ZREM', 'app0000:attenteRessource:' .. att, membre)
    end
    redis.call('HSET', KEYS[1], 'jetonsARendre', '1')
    redis.call('SADD', 'app0000:jetonsARendre', membre)
    return 2
  end
  return 0
end
if statut == 'WAITING' and perime then
  return 1
end
return 0
