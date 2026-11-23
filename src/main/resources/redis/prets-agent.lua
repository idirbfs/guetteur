-- Runs prêts d'un agent. Ventile d'abord les retries échus (file commune des runs AGENT) vers la file de leur agent,
-- puis lit celle de l'agent en retirant les entrées périmées (run plus PENDING, ou visant un autre agent). Lecture seule
-- pour les runs prêts : ils restent dans la file jusqu'à leur remise.
-- KEYS[1] = file commune app0000:pret:AGENT, KEYS[2] = file de l'agent
-- ARGV[1] = n, ARGV[2] = id de l'agent
-- Retour : liste de "<production>:<run>".
local function cle(membre)
  local p, r = string.match(membre, '^(%d+):(%d+)$')
  return 'app0000:{p' .. p .. '}:run:' .. r
end
local commune = redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES')
for i = 1, #commune, 2 do
  local h = cle(commune[i])
  local cible = redis.call('HGET', h, 'agentCible')
  if redis.call('HGET', h, 'statut') ~= 'PENDING' then
    redis.call('ZREM', KEYS[1], commune[i])
  elseif cible then
    redis.call('ZREM', KEYS[1], commune[i])
    redis.call('ZADD', 'app0000:pret:AGENT:' .. cible, commune[i + 1], commune[i])
  end
end
local res = {}
local n = tonumber(ARGV[1])
for _, membre in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
  local h = cle(membre)
  if redis.call('HGET', h, 'statut') ~= 'PENDING' or redis.call('HGET', h, 'agentCible') ~= ARGV[2] then
    redis.call('ZREM', KEYS[2], membre)
  elseif #res < n then
    res[#res + 1] = membre
  end
end
return res
