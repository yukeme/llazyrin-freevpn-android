package ru.llazyrin.goblinvpn.nodes;

/**
 * Canonical identifiers and metadata for modular feature nodes.
 */
public enum NodeId {
    PREDICTIVE_ROUTING(
            "predictive_routing",
            "Предиктивная маршрутизация",
            "Прогнозный подбор узлов и превентивное переключение по качеству туннеля",
            true
    ),
    CASCADE_CONFIG_FAILOVER(
            "cascade_config_failover",
            "Каскадный резерв конфигураций",
            "Трёхуровневый опрос источников конфигураций (GitHub, CDN, резерв)",
            true
    ),
    SEAMLESS_UPDATE_BANNER(
            "seamless_update_banner",
            "Баннер обновления",
            "Ненавязчивое уведомление о выходе новой версии приложения",
            true
    ),
    TELEMETRY_UI(
            "telemetry_ui",
            "Телеметрия трафика",
            "Отображение длительности сессии, объёма трафика и скорости",
            true
    ),
    LIVE_PING_UI(
            "live_ping_ui",
            "Живой пинг",
            "Периодическая проверка задержки активного VPN-туннеля",
            true
    ),
    SERVER_DISCOVERY(
            "server_discovery",
            "Обнаружение серверов",
            "Сбор, фильтрация и выбор целевого VPN-сервера",
            true
    ),
    COMMUNITY_POOL(
            "community_pool",
            "Пул сообщества",
            "Загрузка и обмен проверенными узлами сообщества",
            true
    ),
    WHITELIST_BYPASS(
            "whitelist_bypass",
            "Обход по белым спискам",
            "Приоритизация CIDR/SNI для мобильных сетей и анти-DPI",
            true
    ),
    AD_MONETIZATION(
            "ad_monetization",
            "Рекламный модуль",
            "Управление бесплатными сессиями и бонусными режимами",
            true
    ),
    NOTIFICATION_JOURNAL(
            "notification_journal",
            "Журнал уведомлений",
            "Системные объявления и входящие сообщения",
            true
    ),
    AUTH_GATEKEEPER(
            "auth_gatekeeper",
            "Контроль доступа",
            "Проверка авторизации и состояния устройства",
            true
    ),
    STARFIELD_FX(
            "starfield_fx",
            "Звёздный фон",
            "Анимированный фоновый эффект на главном экране",
            true
    );

    private final String id;
    private final String titleRu;
    private final String descriptionRu;
    private final boolean defaultEnabled;

    NodeId(String id, String titleRu, String descriptionRu, boolean defaultEnabled) {
        this.id = id;
        this.titleRu = titleRu;
        this.descriptionRu = descriptionRu;
        this.defaultEnabled = defaultEnabled;
    }

    public String getId() {
        return id;
    }

    public String getTitleRu() {
        return titleRu;
    }

    public String getDescriptionRu() {
        return descriptionRu;
    }

    public boolean isDefaultEnabled() {
        return defaultEnabled;
    }

    public static NodeId fromId(String rawId) {
        if (rawId == null) {
            return null;
        }
        String normalized = rawId.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        for (NodeId node : values()) {
            if (node.id.equalsIgnoreCase(normalized) || node.name().equalsIgnoreCase(normalized)) {
                return node;
            }
        }
        return null;
    }
}
