-- Retire des productions actives et des productions à évaluer celles dont le hash de production a disparu (jamais une
-- production saine). KEYS[1] = actives, KEYS[2] = à évaluer ; ARGV = identifiants de production.
-- Renvoie les identifiants retirés (ceux qui étaient dans les actives).
local retirees = {}
for i = 1, #ARGV do
  local id = ARGV[i]
  if redis.call('EXISTS', 'app0000:{p' .. id .. '}:prod') == 0 then
    local etait = redis.call('ZREM', KEYS[1], id)
    redis.call('ZREM', KEYS[2], id)
    if etait == 1 then
      retirees[#retirees + 1] = id
    end
  end
end
return retirees
