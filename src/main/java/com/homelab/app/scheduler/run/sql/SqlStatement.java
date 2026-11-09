package com.homelab.app.scheduler.run.sql;

import java.util.List;

/** Une instruction SQL prête pour un PreparedStatement : {@code ?} pour chaque lien, noms dans l'ordre. */
public record SqlStatement(String sql, List<String> params) {
}
