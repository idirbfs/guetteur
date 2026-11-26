-- Réinscrit à évaluer les productions ACTIVES qui ne sont pas déjà dans la file d'évaluation (jamais un score existant,
-- jamais une production terminée). KEYS[1] = actives, KEYS[2] = à évaluer ; ARGV[1] = score, ARGV[2..] = identifiants.
-- Renvoie les identifiants réinscrits.
local fait = {}
for i = 2, #ARGV do
  local id = ARGV[i]
  if redis.call('ZSCORE', KEYS[1], id) and not redis.call('ZSCORE', KEYS[2], id) then
    redis.call('ZADD', KEYS[2], ARGV[1], id)
    fait[#fait + 1] = id
  end
end
return fait
