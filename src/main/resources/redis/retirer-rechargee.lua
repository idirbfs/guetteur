-- Retire une production rechargée dont l'action a été refusée : seulement si elle est close et rechargée sans avoir été rouverte
-- (epoch = 1). Supprime la production, ses runs et la clé d'unicité.
-- KEYS[1] = hash prod, KEYS[2] = set des runs ; ARGV[1] = id de production
-- Retour : 1 si retirée, 0 sinon.
local st = redis.call('HGET', KEYS[1], 'statut')
if not (st == 'DONE_OK' or st == 'DONE_KO' or st == 'ABORTED' or st == 'SKIPPED')
    or tonumber(redis.call('HGET', KEYS[1], 'epoch') or '0') ~= 1 then
  return 0
end
for _, id in ipairs(redis.call('SMEMBERS', KEYS[2])) do
  redis.call('DEL', 'app0000:{p' .. ARGV[1] .. '}:run:' .. id)
end
redis.call('DEL', 'app0000:unique:' .. redis.call('HGET', KEYS[1], 'chaine') .. ':' .. redis.call('HGET', KEYS[1], 'date') .. ':'
  .. redis.call('HGET', KEYS[1], 'occurrence'))
redis.call('DEL', KEYS[2], KEYS[1])
return 1
