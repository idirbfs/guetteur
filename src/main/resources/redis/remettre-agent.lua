-- Remise d'un lot de runs à un agent, atomique : pour chaque demande, CAS PENDING (prêt pour CET agent, sans retry en attente)
-- -> RUNNING, tentative + 1, début, lancement et agent figés, remisLe = maintenant, recuLe vidé ; sorti des files, ajouté aux
-- runs en cours de l'agent et à run -> production ; index lancement -> run (TTL) ; production PENDING -> RUNNING ; événement.
-- S'arrête quand runsMax runs RUNNING figés sur l'agent sont atteints (les membres périmés de l'ensemble sont retirés d'abord).
-- KEYS[1] = file commune AGENT, KEYS[2] = file de l'agent, KEYS[3] = ensemble des runs en cours de l'agent,
-- KEYS[4] = flux, KEYS[5] = hash run -> production
-- ARGV[1] = id agent, ARGV[2] = runsMax, ARGV[3] = maintenant (ms), ARGV[4] = maintenant (ISO-8601), ARGV[5] = TTL de l'index (s),
-- puis des triplets production, run, lancementId.
-- Retour : liste des "<production>:<run>" remis.
local function cle(membre)
  local p, r = string.match(membre, '^(%d+):(%d+)$')
  return 'app0000:{p' .. p .. '}:run:' .. r
end
for _, membre in ipairs(redis.call('SMEMBERS', KEYS[3])) do
  local h = cle(membre)
  if redis.call('HGET', h, 'statut') ~= 'RUNNING' or redis.call('HGET', h, 'agent') ~= ARGV[1] then
    redis.call('SREM', KEYS[3], membre)
  end
end
local places = tonumber(ARGV[2]) - redis.call('SCARD', KEYS[3])
local pris = {}
for i = 6, #ARGV, 3 do
  if places <= 0 then
    break
  end
  local prod, run, lid = ARGV[i], ARGV[i + 1], ARGV[i + 2]
  local membre = prod .. ':' .. run
  local h = 'app0000:{p' .. prod .. '}:run:' .. run
  local prochain = redis.call('HGET', h, 'prochainEssai')
  if redis.call('HGET', h, 'statut') == 'PENDING' and redis.call('HGET', h, 'agentCible') == ARGV[1]
      and (not prochain or prochain == '') then
    local tentative = tonumber(redis.call('HGET', h, 'tentative') or '0') + 1
    redis.call('HSET', h, 'statut', 'RUNNING', 'tentative', tentative, 'debut', ARGV[4], 'lancementId', lid,
      'agent', ARGV[1], 'remisLe', ARGV[3], 'recuLe', '')
    redis.call('ZREM', KEYS[1], membre)
    redis.call('ZREM', KEYS[2], membre)
    redis.call('SADD', KEYS[3], membre)
    redis.call('HSET', KEYS[5], run, prod)
    redis.call('SET', 'app0000:lancement:' .. lid, membre, 'EX', ARGV[5])
    local cleProd = 'app0000:{p' .. prod .. '}:prod'
    if redis.call('HGET', cleProd, 'statut') == 'PENDING' then
      redis.call('HSET', cleProd, 'statut', 'RUNNING', 'debut', ARGV[4])
    end
    redis.call('XADD', KEYS[4], 'MAXLEN', '~', 1000000, '*', 'production', prod, 'run', run, 'statut', 'RUNNING')
    pris[#pris + 1] = membre
    places = places - 1
  end
end
return pris
