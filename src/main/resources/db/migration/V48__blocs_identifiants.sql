-- Blocs d'identifiants du moteur Redis (#216) : un nextval réserve [v, v + 9 999]. Plage disjointe des identités de run et
-- production (moteur postgres, encore actif) : à partir de 10^12, sous 2^53 (exact en JavaScript).
CREATE SEQUENCE run_id_bloc START WITH 1000000000000 INCREMENT BY 10000;
CREATE SEQUENCE production_id_bloc START WITH 1000000000000 INCREMENT BY 10000;
