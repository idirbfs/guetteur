-- Recharge une production archivée (action d'un opérateur) : production, runs, clé d'unicité reposée, dernière occurrence.
-- Idempotent : rien n'est écrit si la production existe déjà. La production reste close (ni active, ni à évaluer).
-- KEYS[1] = clé d'unicité, KEYS[2] = hash prod, KEYS[3] = set des runs, KEYS[4] = dernière occurrence (chaîne, date),
-- KEYS[5..] = hash des runs (même ordre que ARGV)
-- ARGV[1] = id de production, ARGV[2] = occurrence, ARGV[3] = nombre de paires de la production, puis ces paires,
-- puis pour chaque run : id, nombre de paires, paires.
-- Retour : 1 si rechargée, 0 si la production existe déjà.
if redis.call('EXISTS', KEYS[2]) == 1 then
  return 0
end
redis.call('SET', KEYS[1], ARGV[1])
local i = 4
for _ = 1, tonumber(ARGV[3]) do
  redis.call('HSET', KEYS[2], ARGV[i], ARGV[i + 1])
  i = i + 2
end
local k = 5
while i <= #ARGV do
  local runId = ARGV[i]
  local m = tonumber(ARGV[i + 1])
  i = i + 2
  for _ = 1, m do
    redis.call('HSET', KEYS[k], ARGV[i], ARGV[i + 1])
    i = i + 2
  end
  redis.call('SADD', KEYS[3], runId)
  k = k + 1
end
local derniere = redis.call('GET', KEYS[4])
if (not derniere) or tonumber(derniere) < tonumber(ARGV[2]) then
  redis.call('SET', KEYS[4], ARGV[2])
end
return 1
