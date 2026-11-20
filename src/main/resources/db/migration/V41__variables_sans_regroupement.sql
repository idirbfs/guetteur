-- Variables sans ancien regroupement : la portée APPLICATION (scope_id = id de l'ancien regroupement) disparaît.
-- Chaque variable est recopiée en portée CHAIN dans chaque chaîne de cet ancien regroupement qui n'a pas déjà une
-- variable de même nom (la chaîne l'emportait déjà : sa valeur est conservée), avec les mêmes attributs (valeur,
-- secret). Aucune valeur n'est journalisée. Puis toutes les lignes APPLICATION sont supprimées.
INSERT INTO variable (scope, scope_id, name, var_value, secret)
SELECT 'CHAIN', c.id, v.name, v.var_value, v.secret
FROM variable v
JOIN chain c ON c.application_id = v.scope_id
WHERE v.scope = 'APPLICATION'
  AND NOT EXISTS (SELECT 1 FROM variable x WHERE x.scope = 'CHAIN' AND x.scope_id = c.id AND x.name = v.name);

-- chain.version n'est pas incrémentée (comme V21) : même résultat pour le moteur, la valeur effective ne change pas.
DELETE FROM variable WHERE scope = 'APPLICATION';
