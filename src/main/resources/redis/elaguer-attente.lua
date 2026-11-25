-- Retire une ressource de l'ensemble des ressources en attente quand plus aucun run ne l'attend (atomique : une inscription
-- concurrente ne peut pas être perdue entre le test et le retrait).
-- KEYS[1] = file d'attente de la ressource ; ARGV[1] = id de la ressource
-- Retour : 1 si retirée.
if redis.call('ZCARD', KEYS[1]) == 0 then
  redis.call('SREM', 'app0000:ressourcesEnAttente', ARGV[1])
  return 1
end
return 0
