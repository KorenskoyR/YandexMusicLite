# Синхронизация с исходным проектом

- `origin`: [djmustdie-png/YandexMusicLite](https://github.com/djmustdie-png/YandexMusicLite), наш форк.
- `upstream`: [KorenskoyR/YandexMusicLite](https://github.com/KorenskoyR/YandexMusicLite), оригинал. В его репозиторий ничего не отправляем.

## Первичная настройка после клонирования форка

```sh
git remote add upstream https://github.com/KorenskoyR/YandexMusicLite.git
git remote set-url --push upstream /dev/null
git fetch upstream
```

Если `upstream` уже настроен, повторно добавлять его не нужно. Проверить адреса: `git remote -v`.

## Перенос обновлений

После публикации ветки `beta` начните с актуальной версии форка:

```sh
git fetch origin beta
git fetch upstream main
git switch -c sync/upstream origin/beta
git log --oneline HEAD..upstream/main
git diff HEAD...upstream/main -- gradle app/build.gradle.kts
```

Для обновления только библиотек переносите связанные изменения небольшими коммитами. Учитывайте каталог версий, плагины и изменения кода, которых требуют новые версии библиотек. Для полной синхронизации объедините `upstream/main` с этой отдельной веткой, решите конфликты и проверьте сборку до переноса в `beta`. Не меняйте уже опубликованные теги или историю веток.

Перед переносом проверьте музыку и подкасты по отдельности: запуск эпизода, паузу, перемотку, управление в шторке и обновление приложения без удаления данных. Для публикации используйте только публичный APK без локальных настроек для Samsung. Слияния и успешные проверки сами по себе не публикуют сборку.
