-- Remet dans leur file de prêts les runs dont l'échéance de retry est atteinte. Chaque échéance retry: est retirée (ZREM)
-- avant d'être traitée : une seule réplique la prend. Les autres échéances du zset ne sont pas touchées.
-- Le run repasse dans sa file à son rang d'origine (scorePret) ; pretLe est remis à maintenant (début de l'attente).
-- KEYS[1] = zset des échéances
-- ARGV[1] = maintenant (ms), ARGV[2] = nombre maximal d'échéances examinées
-- Retour : nombre de runs remis dans leur file.
local dues = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
local remis = 0
for _, membre in ipairs(dues) do
  local prod, run = string.match(membre, '^retry:(%d+):(%d+)$')
  if prod then
    redis.call('ZREM', KEYS[1], membre)
    local cle = 'app0000:{p' .. prod .. '}:run:' .. run
    if redis.call('HGET', cle, 'statut') == 'PENDING' then
      redis.call('HDEL', cle, 'prochainEssai')
      if redis.call('HGET', cle, 'avecRessources') == '1' then
        -- un run à ressources doit les réserver de nouveau avant d'entrer en file : le moteur le fera (aReserver)
        redis.call('HSET', cle, 'attenteRessource', '0', 'motif', 'en attente de la réservation des ressources')
        redis.call('ZADD', 'app0000:aReserver', ARGV[1], prod .. ':' .. run)
      else
        local type = redis.call('HGET', cle, 'type')
        redis.call('HSET', cle, 'pretLe', ARGV[1])
        redis.call('ZADD', 'app0000:pret:' .. type, redis.call('HGET', cle, 'scorePret') or '0', prod .. ':' .. run)
        remis = remis + 1
      end
    end
  end
end
return remis
