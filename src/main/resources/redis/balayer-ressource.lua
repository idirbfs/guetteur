-- Balayage d'une ressource : rend les jetons des runs qui ne devraient plus en détenir.
--   - run absent ou terminal (DONE_OK, DONE_KO, SKIPPED, ABORTED) : fin ou abandon sans libération ;
--   - run PENDING en attente d'un retry (prochainEssai) : jetons rendus au retry non faits ;
--   - réservation abandonnée : run PENDING non pris (ni prise en cours) ou WAITING, jeton plus vieux que son TTL.
--     Un run PENDING repart en attente hors file (attenteRessource = 0, aReserver) : il ne sera jamais lancé sans jeton.
-- Un run RUNNING, ou pris en attente de démarrage, ne perd jamais son jeton. Tous les jetons du run sont rendus (pas
-- seulement ceux de cette ressource) ; sans run, seul le jeton de cette ressource.
-- KEYS[1] = hash de la ressource ; ARGV[1] = maintenant (ms), ARGV[2] = id de la ressource
-- Retour : nombre de runs dont les jetons ont été rendus.
local maintenant = tonumber(ARGV[1])
local function rendre(cleRun, champ)
  local ids = {}
  local present = false
  local liste = redis.call('HGET', cleRun, 'ressources')
  if liste and liste ~= '' and liste ~= '-' then
    for id in string.gmatch(liste, '(%d+):%d+') do
      ids[#ids + 1] = id
      if id == ARGV[2] then present = true end
    end
  end
  if not present then ids[#ids + 1] = ARGV[2] end
  for _, id in ipairs(ids) do
    local cle = 'app0000:ressource:' .. id
    local jeton = redis.call('HGET', cle, champ)
    if jeton then
      redis.call('HDEL', cle, champ)
      redis.call('HINCRBY', cle, 'u', -tonumber(string.match(jeton, '^(%d+)|')))
      redis.call('SADD', 'app0000:ressourcesLiberees', id)
    end
  end
  redis.call('HDEL', cleRun, 'ressources')
end
local tout = redis.call('HGETALL', KEYS[1])
local rendus = 0
local restants = 0
for i = 1, #tout, 2 do
  local champ = tout[i]
  if champ ~= 'u' then
    local prod, run = string.match(champ, '^(%d+):(%d+)$')
    local acquis, ttl = string.match(tout[i + 1], '^%d+|(%d+)|(%d+)$')
    local cleRun = 'app0000:{p' .. prod .. '}:run:' .. run
    local statut = redis.call('HGET', cleRun, 'statut')
    local rendre_ = false
    local relancer = false
    local perime = maintenant - tonumber(acquis) > tonumber(ttl)
    if not statut or statut == 'DONE_OK' or statut == 'DONE_KO' or statut == 'SKIPPED' or statut == 'ABORTED' then
      rendre_ = true
    elseif statut == 'PENDING' then
      local retry = redis.call('HGET', cleRun, 'prochainEssai')
      if retry and retry ~= '' then
        rendre_ = true
      elseif perime and not redis.call('ZSCORE', 'app0000:prises', champ) then
        rendre_ = true
        relancer = true
      end
    elseif statut == 'WAITING' and perime then
      rendre_ = true
    end
    if rendre_ then
      rendre(cleRun, champ)
      if relancer then
        local type = redis.call('HGET', cleRun, 'type')
        redis.call('ZREM', 'app0000:pret:' .. type, champ)
        local att = redis.call('HGET', cleRun, 'attenteRessource')
        if att and att ~= '' then
          redis.call('ZREM', 'app0000:attenteRessource:' .. att, champ)
        end
        redis.call('HSET', cleRun, 'attenteRessource', '0', 'motif', 'en attente de la réservation des ressources')
        redis.call('ZADD', 'app0000:aReserver', ARGV[1], champ)
      end
      rendus = rendus + 1
    else
      restants = restants + 1
    end
  end
end
if restants == 0 then
  redis.call('SREM', 'app0000:ressourcesActives', ARGV[2])
end
return rendus
