-- Crée une production et ses runs (tous les statuts passés par l'appelant), les inscrit parmi les actives.
-- KEYS[1] = hash prod, KEYS[2] = set des runs, KEYS[3] = zset actives, KEYS[4..] = hash des runs (même ordre que ARGV)
-- ARGV[1] = score (date prévue, ms), ARGV[2] = id de production, ARGV[3] = nombre de champs de la production (paires),
-- puis les paires champ/valeur de la production, puis pour chaque run : id, nombre de paires, paires.
local i = 4
local n = tonumber(ARGV[3])
for _ = 1, n do
  redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1])
  i = i + 2
end
local k = 4
while i <= #ARGV do
  local runId = ARGV[i]
  local m = tonumber(ARGV[i + 1])
  i = i + 2
  for _ = 1, m do
    redis.call('HSET', KEYS[k], ARGV[i], ARGV[i + 1])
    i = i + 2
  end
  redis.call('SADD', KEYS[2], runId)
  k = k + 1
end
redis.call('ZADD', KEYS[3], ARGV[1], ARGV[2])
return 1
