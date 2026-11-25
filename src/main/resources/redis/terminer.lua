-- Fin d'un run (DONE_OK / DONE_KO) ou échec suivi d'un nouvel essai (retry), en un script :
-- CAS RUNNING (+ tentative si fournie), champs de fin, place K8S rendue, correspondance run -> production retirée,
-- événement ajouté au flux. Fin : la production est réinscrite parmi les productions à évaluer (ses successeurs dépendent
-- de cette fin). Retry : le run repasse PENDING avec prochainEssai et une échéance retry:<production>:<run> ; il n'est pas
-- mis en file (relancer.lua le fait à l'échéance).
-- KEYS[1] = hash du run, KEYS[2] = flux des événements, KEYS[3] = compteur global K8S, KEYS[4] = hash run -> production,
-- KEYS[5] = zset des productions à évaluer, KEYS[6] = zset des échéances (retries),
-- KEYS[7] = zset des échéances de suivi des runs (timeout) : le membre de la tentative qui se termine en est retiré, il ne
-- reste que les runs réellement sans fin (sinon le zset croît d'une entrée par run démarré pendant 15 minutes)
-- ARGV[1] = tentative attendue ('' = toute), ARGV[2] = statut cible (DONE_OK, DONE_KO ou PENDING pour un retry),
-- ARGV[3] = code ('' = aucun), ARGV[4] = détails, ARGV[5] = fin (ISO-8601), ARGV[6] = id de production, ARGV[7] = id du run,
-- ARGV[8] = prochain essai (ms, retry seulement)
-- Retour : -1 run absent, 0 CAS perdu (plus RUNNING, ou autre tentative), 1 fait, 2 fait et le run détient des jetons de
-- ressources (l'appelant les rend : sans jeton, un appel de script par fin est évité).

-- Vrai si tous les runs de la production sont terminés : seul cas où la fin d'un run sans successeur à débloquer change quelque
-- chose (la clôture). S'arrête au premier run non terminé.
local function tous_termines()
  local base = 'app0000:{p' .. ARGV[6] .. '}:run:'
  for _, rid in ipairs(redis.call('SMEMBERS', 'app0000:{p' .. ARGV[6] .. '}:runs')) do
    local st = redis.call('HGET', base .. rid, 'statut')
    if st == 'WAITING' or st == 'PENDING' or st == 'RUNNING' or st == 'HELD' then
      return false
    end
  end
  return true
end

-- Vrai si la fin de ce run peut faire avancer la production : un successeur en attente a tous ses prérequis terminés, ou la
-- production peut se clore. Run créé sans topologie (champ absent) ou prérequis introuvable : vrai, comme avant. Mêmes états
-- « non terminés » que MoteurRedis.satisfactions.
local function evaluer_si_utile()
  local suc = redis.call('HGET', KEYS[1], 'suc')
  if not suc then
    return true
  end
  if suc == '' then
    return tous_termines()
  end
  local base = 'app0000:{p' .. ARGV[6] .. '}:run:'
  local enAttente = false
  for sid in string.gmatch(suc, '[^,]+') do
    if redis.call('HGET', base .. sid, 'statut') == 'WAITING' then
      enAttente = true
      local pre = redis.call('HGET', base .. sid, 'pre')
      if not pre then
        return true
      end
      local pret = true
      for pid in string.gmatch(pre, '[^,]+') do
        local st = redis.call('HGET', base .. pid, 'statut')
        if not st then
          return true
        end
        if st == 'WAITING' or st == 'PENDING' or st == 'RUNNING' or st == 'HELD' then
          pret = false
          break
        end
      end
      if pret then
        return true
      end
    end
  end
  if enAttente then
    return false
  end
  return tous_termines() -- successeurs déjà terminés (sautés) : seule la clôture reste possible
end

if redis.call('EXISTS', KEYS[1]) == 0 then
  return -1
end
if redis.call('HGET', KEYS[1], 'statut') ~= 'RUNNING' then
  return 0
end
if ARGV[1] ~= '' and tonumber(redis.call('HGET', KEYS[1], 'tentative') or '0') ~= tonumber(ARGV[1]) then
  return 0
end
redis.call('ZREM', KEYS[7], 'timeout:' .. ARGV[6] .. ':' .. ARGV[7] .. ':' .. (redis.call('HGET', KEYS[1], 'tentative') or '0'))
local instance = redis.call('HGET', KEYS[1], 'instance')
if instance and instance ~= '' then
  redis.call('SREM', 'app0000:enCours:' .. instance, ARGV[6] .. ':' .. ARGV[7]) -- sort de l'index des runs en cours
end
redis.call('HSET', KEYS[1], 'statut', ARGV[2], 'code', ARGV[3], 'details', ARGV[4])
redis.call('HDEL', KEYS[4], ARGV[7])
if redis.call('HGET', KEYS[1], 'type') == 'K8S_JOB' and tonumber(redis.call('GET', KEYS[3]) or '0') > 0 then
  redis.call('DECR', KEYS[3])
end
if ARGV[2] == 'PENDING' then
  redis.call('HSET', KEYS[1], 'fin', '', 'prochainEssai', ARGV[8])
  redis.call('ZADD', KEYS[6], ARGV[8], 'retry:' .. ARGV[6] .. ':' .. ARGV[7])
else
  redis.call('HSET', KEYS[1], 'fin', ARGV[5])
  -- la production n'est réinscrite que si cette fin peut changer quelque chose (successeur prêt, ou dernier maillon)
  if evaluer_si_utile() then
    redis.call('ZADD', KEYS[5], 0, ARGV[6])
  end
end
redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[6], 'run', ARGV[7], 'statut', ARGV[2])
local jetons = redis.call('HGET', KEYS[1], 'ressources')
if jetons and jetons ~= '' then
  return 2
end
return 1
