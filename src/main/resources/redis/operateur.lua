-- Action d'un opérateur sur un run ou sur une production, en un script (miroir de MagasinMemoire.agirSurRun / agirSurProduction).
-- Le run sort du circuit d'exécution s'il n'y reste pas : file de prêts, prise, échéance de retry, correspondance run -> production,
-- place K8S (rendue s'il était RUNNING ou pris). Les runs remis en jeu réinscrivent la production à évaluer ; chaque run modifié
-- ajoute un événement. Une production close qui rouvre incrémente son epoch (protection contre la purge par l'archiveur).
-- KEYS[1] = hash de la production, KEYS[2] = set de ses runs, KEYS[3] = flux des événements, KEYS[4] = compteur global K8S,
-- KEYS[5] = hash run -> production, KEYS[6] = zset des productions à évaluer, KEYS[7] = zset des échéances,
-- KEYS[8] = zset des prises, KEYS[9] = zset des productions actives, KEYS[10] = flux d'archivage
-- ARGV[1] = portée (RUN | PRODUCTION), ARGV[2] = action, ARGV[3] = statut cible (DEFINIR), ARGV[4] = trace ('' = aucune),
-- ARGV[5] = maintenant (ISO-8601), ARGV[6] = maintenant (ms), ARGV[7] = id de production,
-- RUN : ARGV[8] = id du run, ARGV[9] = statut attendu ('' = aucun : sinon STATUT_REFUSE s'il diffère) ; PRODUCTION RELANCER : ARGV[8] = version de la chaîne (0 = inchangée), ARGV[9] = nombre de runs
-- ajoutés puis, pour chacun, id, étape, job, type.
-- Retour : {code, statut du run avant, statut de la production, nombre de runs touchés}.
local DETAILS_MAX = 500
local portee, action, cible, trace, iso, prod = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5], ARGV[7]
local kp = KEYS[1]

local function reponse(code, avant, ps, touches)
  return {code, avant or '', ps or '', tostring(touches or 0)}
end

if redis.call('EXISTS', kp) == 0 then
  return reponse('ABSENTE')
end
local ps = redis.call('HGET', kp, 'statut')
local kActivesChaine = 'app0000:chaine:' .. redis.call('HGET', kp, 'chaine') .. ':actives'

local function cleRun(id)
  return 'app0000:{p' .. prod .. '}:run:' .. id
end

local function fermee(s)
  return s == 'DONE_OK' or s == 'DONE_KO' or s == 'ABORTED' or s == 'SKIPPED'
end

-- borne à DETAILS_MAX octets (la fin est conservée) sans couper un caractère UTF-8
local function borner(s)
  if #s <= DETAILS_MAX then
    return s
  end
  s = string.sub(s, #s - DETAILS_MAX + 1)
  while #s > 0 do
    local b = string.byte(s, 1)
    if b >= 128 and b < 192 then
      s = string.sub(s, 2)
    else
      break
    end
  end
  return s
end

local function ajouter(existant, t)
  if t == '' then
    return existant
  end
  if existant == '' then
    return borner(t)
  end
  return borner(existant .. ' | ' .. t)
end

local function devant(existant, t)
  if t == '' then
    return existant
  end
  if existant == '' then
    return borner(t)
  end
  return borner(t .. ' | ' .. existant)
end

local function publier(id, statut)
  redis.call('XADD', KEYS[3], 'MAXLEN', '~', 1000000, '*', 'production', prod, 'run', id, 'statut', statut)
end

local function sortir(id, kr)
  local type = redis.call('HGET', kr, 'type')
  local statut = redis.call('HGET', kr, 'statut')
  local pris = redis.call('HEXISTS', kr, 'jeton') == 1
  redis.call('ZREM', 'app0000:pret:' .. type, prod .. ':' .. id)
  redis.call('ZREM', KEYS[8], prod .. ':' .. id)
  redis.call('ZREM', KEYS[7], 'retry:' .. prod .. ':' .. id)
  redis.call('HDEL', KEYS[5], id)
  redis.call('HDEL', kr, 'jeton', 'retardMs', 'prochainEssai', 'sortie')
  if type == 'K8S_JOB' and (statut == 'RUNNING' or pris) and tonumber(redis.call('GET', KEYS[4]) or '0') > 0 then
    redis.call('DECR', KEYS[4])
  end
end

local function remettre(id, kr, effacerSaut)
  sortir(id, kr)
  redis.call('HSET', kr, 'statut', 'WAITING', 'tentative', '0', 'debut', '', 'fin', '', 'instance', '', 'code', '')
  if effacerSaut then
    redis.call('HSET', kr, 'saute', '0')
  end
  publier(id, 'WAITING')
end

local function remettreSautes()
  local n = 0
  for _, id in ipairs(redis.call('SMEMBERS', KEYS[2])) do
    local kr = cleRun(id)
    if redis.call('HGET', kr, 'statut') == 'SKIPPED' and redis.call('HGET', kr, 'saute') ~= '1' then
      remettre(id, kr, false)
      n = n + 1
    end
  end
  return n
end

local function actives()
  redis.call('SADD', kActivesChaine, prod)
  redis.call('ZADD', KEYS[9], 0, prod)
end

local function rouvrir()
  redis.call('HSET', kp, 'statut', 'RUNNING', 'fin', '')
  if fermee(ps) then
    redis.call('HINCRBY', kp, 'epoch', 1)
    actives()
  end
end

-- production active : à réévaluer ; production close rechargée : elle repart vers l'archive
local function apres()
  if fermee(redis.call('HGET', kp, 'statut')) then
    if tonumber(redis.call('HGET', kp, 'epoch') or '0') > 0 then
      redis.call('XADD', KEYS[10], '*', 'production', prod)
    end
  else
    redis.call('ZADD', KEYS[6], 0, prod)
  end
end

if portee == 'RUN' then
  local id = ARGV[8]
  local kr = cleRun(id)
  if redis.call('EXISTS', kr) == 0 then
    return reponse('ABSENTE')
  end
  local avant = redis.call('HGET', kr, 'statut')
  local details = redis.call('HGET', kr, 'details') or ''
  local ouvrir = false
  local function refus()
    return reponse('STATUT_REFUSE', avant, ps, 0)
  end
  if (ARGV[9] or '') ~= '' and avant ~= ARGV[9] then
    return refus()
  end
  if action == 'MAINTENIR' then
    if avant ~= 'WAITING' and avant ~= 'PENDING' then
      return refus()
    end
    sortir(id, kr)
    redis.call('HSET', kr, 'statut', 'HELD')
    publier(id, 'HELD')
    return reponse('FAITE', avant, ps, 1)
  elseif action == 'LIBERER' then
    if avant ~= 'HELD' then
      return refus()
    end
    remettre(id, kr, false)
  elseif action == 'SAUTER' then
    if avant ~= 'WAITING' and avant ~= 'PENDING' and avant ~= 'HELD' then
      return refus()
    end
    sortir(id, kr)
    redis.call('HSET', kr, 'statut', 'SKIPPED', 'fin', iso, 'saute', '1', 'details', ajouter(details, trace))
    publier(id, 'SKIPPED')
  elseif action == 'ARRETER' then
    if avant ~= 'WAITING' and avant ~= 'PENDING' and avant ~= 'RUNNING' and avant ~= 'HELD' then
      return refus()
    end
    sortir(id, kr)
    redis.call('HSET', kr, 'statut', 'ABORTED', 'fin', iso, 'details', ajouter(details, trace))
    publier(id, 'ABORTED')
  elseif action == 'FORCER_OK' then
    if avant ~= 'DONE_KO' and avant ~= 'ABORTED' then
      return refus()
    end
    redis.call('HSET', kr, 'statut', 'DONE_OK', 'force', '1', 'details', ajouter(details, trace))
    if (redis.call('HGET', kr, 'fin') or '') == '' then
      redis.call('HSET', kr, 'fin', iso)
    end
    publier(id, 'DONE_OK')
    local remis = remettreSautes()
    ouvrir = ps == 'DONE_KO' or ps == 'ABORTED' or (fermee(ps) and remis > 0)
  elseif action == 'DEFINIR' then
    if avant == cible then
      return reponse('FAITE', avant, ps, 0)
    end
    sortir(id, kr)
    local nouveauxDetails = devant(details, trace)
    if cible == 'DONE_OK' or cible == 'DONE_KO' then
      local code = redis.call('HGET', kr, 'code') or ''
      if code == '' then
        code = cible == 'DONE_OK' and '0' or '1'
      end
      local debut = redis.call('HGET', kr, 'debut') or ''
      if debut == '' then
        debut = iso
      end
      redis.call('HSET', kr, 'statut', cible, 'debut', debut, 'fin', iso, 'code', code, 'details', nouveauxDetails)
    elseif cible == 'RUNNING' then
      redis.call('HSET', kr, 'statut', 'RUNNING', 'tentative', tostring(tonumber(redis.call('HGET', kr, 'tentative') or '0') + 1),
        'debut', iso, 'fin', '', 'instance', '', 'details', nouveauxDetails)
      redis.call('HSET', KEYS[5], id, prod)
      if redis.call('HGET', kr, 'type') == 'K8S_JOB' then
        redis.call('INCR', KEYS[4])
      end
    else
      redis.call('HSET', kr, 'statut', 'WAITING', 'tentative', '0', 'debut', '', 'fin', '', 'instance', '', 'code', '',
        'details', nouveauxDetails)
    end
    publier(id, cible)
    if cible == 'DONE_OK' or cible == 'WAITING' then
      remettreSautes()
    end
    ouvrir = (cible == 'RUNNING' and (fermee(ps) or ps == 'PENDING'))
      or (cible == 'WAITING' and fermee(ps))
      or (cible == 'DONE_OK' and (ps == 'DONE_KO' or ps == 'ABORTED'))
  else
    return redis.error_reply('Action de run inconnue : ' .. action)
  end
  if ouvrir then
    rouvrir()
  end
  apres()
  return reponse('FAITE', avant, ps, 1)
end

-- portée PRODUCTION
local ids = redis.call('SMEMBERS', KEYS[2])
local touches = 0
if action == 'REPRENDRE' then
  for _, id in ipairs(ids) do
    if redis.call('HGET', cleRun(id), 'statut') == 'RUNNING' then
      return reponse('RUN_EN_COURS', '', ps, 0)
    end
  end
  if ps ~= 'DONE_KO' and ps ~= 'ABORTED' then
    return reponse('PRODUCTION_REFUSEE', '', ps, 0)
  end
  local enEchec = 0
  for _, id in ipairs(ids) do
    local st = redis.call('HGET', cleRun(id), 'statut')
    if st == 'DONE_KO' or st == 'ABORTED' then
      enEchec = enEchec + 1
    end
  end
  local enErreur = redis.call('HGET', kp, 'enErreur') == '1'
  if enEchec == 0 and not enErreur then
    return reponse('RIEN_A_REPRENDRE', '', ps, 0)
  end
  for _, id in ipairs(ids) do
    local kr = cleRun(id)
    local st = redis.call('HGET', kr, 'statut')
    if st == 'DONE_KO' or st == 'ABORTED' or (st == 'SKIPPED' and redis.call('HGET', kr, 'saute') ~= '1') then
      remettre(id, kr, false)
      touches = touches + 1
    end
  end
  if enErreur then
    redis.call('HDEL', kp, 'enErreur', 'messageErreur')
    for _, id in ipairs(ids) do
      local kr = cleRun(id)
      if redis.call('HGET', kr, 'type') == 'ERREUR_APPLICATION' and redis.call('HGET', kr, 'statut') == 'DONE_OK' then
        remettre(id, kr, false)
        touches = touches + 1
      end
    end
  end
  rouvrir()
elseif action == 'RELANCER' then
  for _, id in ipairs(ids) do
    remettre(id, cleRun(id), true)
    touches = touches + 1
  end
  local nouveaux = tonumber(ARGV[9])
  for i = 0, nouveaux - 1 do
    local base = 10 + i * 4
    local kr = cleRun(ARGV[base])
    redis.call('HSET', kr, 'etape', ARGV[base + 1], 'job', ARGV[base + 2], 'type', ARGV[base + 3], 'statut', 'WAITING',
      'tentative', '0', 'debut', '', 'fin', '', 'instance', '', 'code', '', 'motif', '', 'saute', '0', 'details', '')
    redis.call('SADD', KEYS[2], ARGV[base])
    publier(ARGV[base], 'WAITING')
    touches = touches + 1
  end
  redis.call('HSET', kp, 'statut', 'PENDING', 'fin', '')
  if tonumber(ARGV[8]) > 0 then
    redis.call('HSET', kp, 'versionChaine', ARGV[8])
  end
  if fermee(ps) then
    redis.call('HINCRBY', kp, 'epoch', 1)
    actives()
  end
elseif action == 'ARRETER' then
  if ps ~= 'PENDING' and ps ~= 'RUNNING' then
    return reponse('PRODUCTION_REFUSEE', '', ps, 0)
  end
  for _, id in ipairs(ids) do
    local kr = cleRun(id)
    local st = redis.call('HGET', kr, 'statut')
    if st == 'WAITING' or st == 'PENDING' or st == 'RUNNING' or st == 'HELD' then
      sortir(id, kr)
      redis.call('HSET', kr, 'statut', 'ABORTED', 'fin', iso, 'details', ajouter(redis.call('HGET', kr, 'details') or '', trace))
      publier(id, 'ABORTED')
      touches = touches + 1
    end
  end
  redis.call('HSET', kp, 'statut', 'ABORTED', 'fin', iso)
  redis.call('SREM', kActivesChaine, prod)
  redis.call('ZREM', KEYS[9], prod)
  redis.call('ZREM', KEYS[6], prod)
  redis.call('XADD', KEYS[10], '*', 'production', prod)
  return reponse('FAITE', '', ps, touches)
else
  return redis.error_reply('Action de production inconnue : ' .. action)
end
apres()
return reponse('FAITE', '', ps, touches)
