-- Prise de runs prêts dans la file de leur type, par n'importe quelle réplique, atomiquement : un run n'est retiré que par
-- un seul appelant. Saute (et retire) les entrées périmées (run absent ou plus PENDING), pose un jeton unique, statut inchangé.
-- KEYS[1] = file de prêts du type, KEYS[2] = compteur global K8S, KEYS[3] = séquence des jetons,
-- KEYS[4] = zset des prises en attente de démarrage (score = instant de prise ms)
-- ARGV[1] = nombre maximal (min du lot et des places), ARGV[2] = 1 si type K8S_JOB, ARGV[3] = limite globale K8S (0 = aucune),
-- ARGV[4] = instance, ARGV[5] = maintenant (ms)
-- Retour : liste à plat production, run, jeton (par run pris).
local n = tonumber(ARGV[1])
local k8s = ARGV[2] == '1'
local limite = tonumber(ARGV[3])
if k8s and limite > 0 then
  local courant = tonumber(redis.call('GET', KEYS[2]) or '0')
  if limite - courant < n then
    n = limite - courant
  end
end
local res = {}
local pris = 0
while pris < n do
  local e = redis.call('ZRANGE', KEYS[1], 0, 0)
  if #e == 0 then
    break
  end
  redis.call('ZREM', KEYS[1], e[1])
  local sep = string.find(e[1], ':', 1, true)
  local prod = string.sub(e[1], 1, sep - 1)
  local run = string.sub(e[1], sep + 1)
  local cle = 'app0000:{p' .. prod .. '}:run:' .. run
  if redis.call('HGET', cle, 'statut') == 'PENDING' then
    local jeton = ARGV[4] .. ':' .. redis.call('INCR', KEYS[3])
    redis.call('HSET', cle, 'jeton', jeton)
    redis.call('ZADD', KEYS[4], ARGV[5], e[1])
    res[#res + 1] = prod
    res[#res + 1] = run
    res[#res + 1] = jeton
    pris = pris + 1
  end
end
if k8s and pris > 0 then
  redis.call('INCRBY', KEYS[2], pris)
end
return res
