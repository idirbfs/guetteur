-- Lecture des runs d'UNE production pour l'évaluation (lecture seule, aucun effet) : seulement les champs que l'évaluation
-- utilise, au lieu de la ligne entière (HGETALL de 14 champs par run, dont les détails). 
-- ARGV[1] = id de production
-- Retour : pour chaque run {id, étape, job, type, statut, tentative, saute} (champs absents = run disparu entre-temps)
local base = 'app0000:{p' .. ARGV[1] .. '}:'
local res = {}
for _, rid in ipairs(redis.call('SMEMBERS', base .. 'runs')) do
  local h = redis.call('HMGET', base .. 'run:' .. rid, 'etape', 'job', 'type', 'statut', 'tentative', 'saute')
  res[#res + 1] = {rid, h[1] or false, h[2] or false, h[3] or false, h[4] or false, h[5] or false, h[6] or false}
end
return res
