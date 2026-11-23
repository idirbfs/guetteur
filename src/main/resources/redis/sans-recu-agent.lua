-- Runs RUNNING de l'agent remis avant ARGV[2] (ms) et sans accusé RECU : leur LANCER est à renvoyer.
-- KEYS[1] = ensemble des runs en cours de l'agent ; ARGV[1] = id agent, ARGV[2] = limite (ms)
-- Retour : liste de "<production>:<run>".
local res = {}
for _, membre in ipairs(redis.call('SMEMBERS', KEYS[1])) do
  local p, r = string.match(membre, '^(%d+):(%d+)$')
  local h = 'app0000:{p' .. p .. '}:run:' .. r
  if redis.call('HGET', h, 'statut') == 'RUNNING' and redis.call('HGET', h, 'agent') == ARGV[1]
      and redis.call('HGET', h, 'recuLe') == '' and tonumber(redis.call('HGET', h, 'remisLe') or '0') < tonumber(ARGV[2]) then
    res[#res + 1] = membre
  end
end
return res
