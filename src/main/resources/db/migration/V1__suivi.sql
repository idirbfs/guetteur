create table commentaire (
    id          bigint primary key,
    type_entree int not null,
    hote        varchar(255) not null,
    service     varchar(255) not null,
    auteur      varchar(255) not null,
    texte       text not null,
    saisi_le    bigint not null,
    persistant  int not null
);
create table arret (
    id          bigint primary key,
    hote        varchar(255) not null,
    service     varchar(255) not null,
    auteur      varchar(255) not null,
    texte       text not null,
    saisi_le    bigint not null,
    debut       bigint not null,
    fin         bigint not null,
    fixe        int not null,
    duree       bigint not null,
    actif_le    bigint not null
);
create table acquittement (
    hote        varchar(255) not null,
    service     varchar(255) not null,
    genre       int not null,
    commentaire bigint not null,
    primary key (hote, service)
);
