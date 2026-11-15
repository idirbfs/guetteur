package com.homelab.app.securite;

import com.homelab.app.domain.Application;
import jakarta.persistence.*;

@Entity
@Table(name = "droit")
public class Droit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Ancien regroupement ; nul pour un droit global, d'environnement ou d'application. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "application_id")
    private Application application;

    /** Environnement porteur (portée {@code ENV:<code>}, V23) ; supprimé en cascade avec lui. */
    @Column(name = "environment_id")
    private Long environmentId;

    /** Chaîne (application de l'interface) porteuse (portée {@code APP:<id>}, V23) ; supprimé en cascade avec elle. */
    @Column(name = "chain_id")
    private Long chainId;

    /** {@code GLOBAL}, code de l'ancien regroupement, {@code ENV:<code>} ou {@code APP:<id>} (colonne non nulle, porte l'unicité). */
    @Column(nullable = false, length = 64)
    private String portee;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private TypeDroit type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ActionDroit action;

    public Droit() {
    }

    /** Droit global (application nulle) ou de l'ancien regroupement. */
    public Droit(Application application, TypeDroit type, ActionDroit action) {
        this.application = application;
        this.portee = application == null ? CodeDroit.GLOBAL : application.getCode();
        this.type = type;
        this.action = action;
    }

    public static Droit pourEnvironnement(Long environmentId, String codeEnvironnement, TypeDroit type, ActionDroit action) {
        Droit d = new Droit(null, type, action);
        d.environmentId = environmentId;
        d.portee = CodeDroit.porteeEnvironnement(codeEnvironnement);
        return d;
    }

    public static Droit pourChaine(Long chainId, TypeDroit type, ActionDroit action) {
        Droit d = new Droit(null, type, action);
        d.chainId = chainId;
        d.portee = CodeDroit.porteeApplication(chainId);
        return d;
    }

    public Long getId() {
        return id;
    }

    public Application getApplication() {
        return application;
    }

    public Long getEnvironmentId() {
        return environmentId;
    }

    public Long getChainId() {
        return chainId;
    }

    public String getPortee() {
        return portee;
    }

    public TypeDroit getType() {
        return type;
    }

    public ActionDroit getAction() {
        return action;
    }

    public CodeDroit codeDroit() {
        return new CodeDroit(CodeDroit.GLOBAL.equals(portee) ? null : portee, type, action);
    }
}
