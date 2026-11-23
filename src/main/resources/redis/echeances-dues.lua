-- Retire et rend les échéances de suivi des runs échues (au plus n), plus ancienne d'abord. Le retrait (ZREM) fait partie du
-- script : un membre n'est rendu qu'à UN appelant, qui est seul à le traiter. Zset distinct de celui des retries.
-- KEYS[1] = zset des échéances de suivi
-- ARGV[1] = maintenant (ms), ARGV[2] = nombre maximal
-- Retour : liste des membres retirés.
local dues = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
for _, membre in ipairs(dues) do
  redis.call('ZREM', KEYS[1], membre)
end
return dues
