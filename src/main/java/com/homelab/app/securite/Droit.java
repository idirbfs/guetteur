package com.homelab.app.securite;

import com.homelab.app.domain.Application;
import jakarta.persistence.*;

@Entity
@Table(name = "droit")
public class Droit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Null = droit global. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "application_id")
    private Application application;

    /** Code de l'application ou GLOBAL (colonne non nulle, porte l'unicité). */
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

    public Droit(Application application, TypeDroit type, ActionDroit action) {
        this.application = application;
        this.portee = application == null ? CodeDroit.GLOBAL : application.getCode();
        this.type = type;
        this.action = action;
    }

    public Long getId() {
        return id;
    }

    public Application getApplication() {
        return application;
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
        return new CodeDroit(application == null ? null : portee, type, action);
    }
}
