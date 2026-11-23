-- Marque la production en erreur (job ERREUR_APPLICATION) ; le premier message est conservé.
-- KEYS[1] = hash de la production ; ARGV[1] = message (déjà rendu et masqué, 500 caractères au plus).
-- Retour : 1 si marquée, 0 si déjà marquée ou inconnue.
if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('HEXISTS', KEYS[1], 'enErreur') == 1 then
  return 0
end
redis.call('HSET', KEYS[1], 'enErreur', '1', 'messageErreur', ARGV[1])
return 1
