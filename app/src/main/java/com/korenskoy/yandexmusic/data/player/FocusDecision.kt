package com.korenskoy.yandexmusic.data.player

/** Decisions of [FocusPolicy], distinct from system commands and observed playback results. */
enum class FocusDecision(val label: String) {
    REQUEST_DELAYED("Запуск отложен до получения фокуса"),
    REQUEST_DENIED("Запуск отклонён, фокус не получен"),
    NO_FOCUS_MANAGER("Запуск без менеджера аудиофокуса"),
    TRANSIENT_PAUSE("Пауза до возврата фокуса"),
    WAIT_FOCUS("Ждём возврата фокуса"),
    WAIT_CALL_END("Ждём освобождения голосового маршрута"),
    CALL_START_BLOCKED("Голосовой маршрут занят, запуск отклонён"),
    WAIT_AFTER_OUTPUT_LOSS("Ждём фокуса после потери аудиовыхода"),
    WAIT_AFTER_DEVICE_PAUSE("Ждём фокуса после паузы с устройства"),
    RESUME("Автовозврат разрешён"),
    RESUME_BLOCKED("Автовозврат заблокирован"),
    LISTENER_CANCELLED("Явная пауза отменила ожидание"),
    ABANDON_CANCELLED("Отказ от фокуса отменил ожидание"),
    PERMANENT_LOSS("Фокус потерян, автовозврата не будет"),
    DUCK("Приглушить музыку"),
    UNDUCK("Снять приглушение"),
    IDLE_GAIN("Воспроизведение не запрошено, отдаём фокус"),
    STALE_TRANSIENT("Временная потеря без запроса проигнорирована")
}
