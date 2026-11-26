-- Acquittement conditionnel d'une notification sortante de la barrière des liens (relais RelaisBarriere) : le champ de
-- app0000:aNotifier (production dépendante -> compteur de notifications) n'est supprimé que si son compteur est celui que le
-- relais a lu avant de livrer. Une clôture survenue entre la lecture et l'acquittement l'a incrémenté : la notification reste,
-- redélivrée au tour suivant (jamais perdue).
-- KEYS[1] = hash aNotifier, ARGV[1] = id de la production dépendante, ARGV[2] = compteur lu
-- Retour : 1 si acquittée, 0 si le compteur a changé (ou si le champ n'existe plus).
if redis.call('HGET', KEYS[1], ARGV[1]) == ARGV[2] then
  redis.call('HDEL', KEYS[1], ARGV[1])
  return 1
end
return 0
