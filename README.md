# Питомник собак

Spring Data JPA, PostgreSQL и Redis. PostgreSQL хранит исходные данные. Redis хранит карточки с TTL, временные счётчики просмотров и восстанавливаемый рейтинг.

## Сущности и связи

`Litter` (Приплод) — Помёт щенков.

`Dog` (Собака) — Собака питомника.

`VeterinaryPassport` (Ветеринарный паспорт) — Паспорт собаки.

`Exhibition` (Выставка) — Выставка собак.

`Participation` (Участие) — Связка «собака ↔ выставка» с оценкой и местом.

Связи:

- **1:N двусторонняя** `Litter — Dog`: владеющая сторона `Dog.litter` (`@ManyToOne` + `@JoinColumn`),
  обратная `Litter.dogs` (`@OneToMany(mappedBy = "litter")`, каскад `PERSIST`/`MERGE`, `orphanRemoval = true`).
- **N:M через сущность-связку** `Dog ↔ Exhibition` через `Participation`
  (две `@ManyToOne` + собственные атрибуты `score`, `place`, уникальность пары «собака + выставка»).
- **1:1** `Dog — VeterinaryPassport`: владеющая сторона `VeterinaryPassport.dog` (`@OneToOne` + `@JoinColumn(unique = true)`),
  обратная `Dog.passport` (`@OneToOne(mappedBy = "dog")`).

## Стек

Java 17+ · Spring Boot 3.3 · Spring Data JPA (Hibernate 6) · PostgreSQL 16 · Redis 8.0.2 · Docker Compose · Flyway · Maven

## Запуск

Для запуска всего проекта достаточно Docker с Compose.

```powershell
docker compose up -d --build
```

Приложение: http://localhost:8080. БД: `jdbc:postgresql://localhost:5432/kennel`
(пользователь/пароль `kennel`/`kennel`). Схему создаёт Flyway (`src/main/resources/db/migration/V1__init.sql`),
Hibernate работает в режиме `ddl-auto: validate`, `open-in-view: false`.

Останавливаем контейнеры командой `docker compose down`. Данные сохраняются в томе `kennel-data`. Чтобы удалить и данные, выполняем `docker compose down -v`.

## Проверка Redis

Выполняем команды в PowerShell 7. Для запросов с JSON используем irm (сокращение для Invoke-RestMethod), для остальных — curl.exe.

Создаём собаку и смотрим её `id` и `version` в ответе. В примерах ниже ID собаки равен `1`, версия равна `0`. Подставляем свои значения в URL, JSON и ключи Redis.

```powershell
irm http://localhost:8080/api/dogs -Method Post -ContentType 'application/json' -Body '{"name":"Rex","breed":"Labrador","gender":"MALE","birthDate":"2022-01-15"}'
```

### Карточка собаки с TTL 60 секунд

`GET /api/dogs/{id}` кэширует JSON из `DogResponseDto`. Изменение собаки, создание её ветпаспорта и удаление собаки из приплода сбрасывают карточку.

Для проверки открываем лог в отдельном терминале и отправляем запросы по одному, чтобы видеть SQL для каждого. Второй GET вызываем в течение 60 секунд после первого.

```powershell
docker compose logs -f --tail=0 app
```

```powershell
curl.exe http://localhost:8080/api/dogs/1
docker compose exec -T redis redis-cli --scan --pattern 'dog-card::*'
docker compose exec -T redis redis-cli TTL dog-card::1
curl.exe http://localhost:8080/api/dogs/1
```

Первый GET даёт SELECT, повторный берёт карточку из кэша. Обновляем собаку, проверяем, что TTL вернул `-2`, и снова читаем карточку. В логе должен появиться SELECT.

```powershell
irm http://localhost:8080/api/dogs/1 -Method Put -ContentType 'application/json' -Body '{"name":"Rex Updated","breed":"Labrador","gender":"MALE","version":0}'
docker compose exec -T redis redis-cli TTL dog-card::1
curl.exe http://localhost:8080/api/dogs/1
```

### Временный счётчик открытий

`POST /api/dogs/{id}/views` регистрирует открытие карточки и возвращает число просмотров. Redis выполняет `INCR` и устанавливает TTL при первом открытии. Через 60 секунд с первого открытия счётчик исчезает.

```powershell
curl.exe -X POST http://localhost:8080/api/dogs/1/views
curl.exe -X POST http://localhost:8080/api/dogs/1/views
docker compose exec -T redis redis-cli GET dog:views:1
docker compose exec -T redis redis-cli TTL dog:views:1
```

### Рейтинг собак по числу выставок

В рейтинг входят собаки с хотя бы одним участием. При успешной регистрации приложение записывает актуальное число участий через `ZADD`. В Redis хранятся ID и баллы. Имена для REST-ответа загружаются из PostgreSQL. `limit` принимает значения от 1 до 100, по умолчанию 10. Места начинаются с 1. При равном счёте Redis сортирует строковые ID в обратном лексикографическом порядке.

Создаём две выставки и смотрим их ID в ответах. В примере это `1` и `2`. Подставляем их в запросы регистрации вместе с ID собаки.

```powershell
irm http://localhost:8080/api/exhibitions -Method Post -ContentType 'application/json' -Body '{"title":"Spring Show","city":"Almaty","eventDate":"2025-03-15"}'
irm http://localhost:8080/api/exhibitions -Method Post -ContentType 'application/json' -Body '{"title":"Autumn Show","city":"Almaty","eventDate":"2025-09-15"}'
irm http://localhost:8080/api/participations -Method Post -ContentType 'application/json' -Body '{"dogId":1,"exhibitionId":1,"score":90,"place":1}'
irm http://localhost:8080/api/participations -Method Post -ContentType 'application/json' -Body '{"dogId":1,"exhibitionId":2,"score":90,"place":1}'
```

```powershell
curl.exe 'http://localhost:8080/api/dogs/ranking?limit=5'
curl.exe http://localhost:8080/api/dogs/1/rank
docker compose exec -T redis redis-cli ZREVRANGE dog:ranking:exhibitions 0 4 WITHSCORES
docker compose exec -T redis redis-cli ZREVRANK dog:ranking:exhibitions 1
```

`ZREVRANK` возвращает индекс с нуля. REST добавляет единицу и возвращает HTTP 404, если собака не участвует в рейтинге.

Чтобы проверить восстановление, удаляем только ключ рейтинга. Следующий запрос пересоберёт его из таблицы `participations`. Такая же пересборка выполняется при запуске приложения.

```powershell
docker compose exec -T redis redis-cli DEL dog:ranking:exhibitions
curl.exe http://localhost:8080/api/dogs/1/rank
docker compose exec -T redis redis-cli ZSCORE dog:ranking:exhibitions 1
```

### Результат проверки в Docker

- Карточка. На первом GET в логе был один SELECT, на повторном SQL не было. TTL ключа составил 59 секунд. После PUT TTL вернул −2, следующий GET снова выполнил SELECT.
- Счётчик. Два POST вернули 1 и 2. В Redis сохранилось значение 2 с оставшимся TTL 58 секунд.
- Рейтинг. После двух регистраций REST показал 2 участия. Балл восстановился из PostgreSQL как после удаления ключа и повторного запроса, так и при перезапуске приложения.

## API

`POST /api/litters` — создать приплод.

`GET /api/litters/{id}` — получить приплод с собаками.

`GET /api/litters/big?from&minDogs` — найти приплоды с заданной даты и с заданным минимумом собак.

`POST /api/litters/{id}/dogs` — добавить собаку в приплод.

`DELETE /api/litters/{id}/dogs/{dogId}` — удалить собаку из приплода.

`POST /api/dogs` — создать собаку, при необходимости указав `litterId`.

`GET /api/dogs/{id}` — получить карточку собаки с приплодом и паспортом.

`PUT /api/dogs/{id}` — обновить собаку с проверкой поля `version`.

`GET /api/dogs/by-breed?breed=` — найти собак по породе.

`GET /api/dogs/younger-than?date=` — найти собак, родившихся после указанной даты.

`GET /api/dogs/search` — найти собак по необязательным фильтрам `breed`, `gender`, `bornAfter`, `bornBefore` и `nameContains`.

`POST /api/dogs/{id}/views` — зарегистрировать просмотр карточки и получить значение счётчика.

`GET /api/dogs/ranking?limit=5` — получить топ собак по числу выставок.

`GET /api/dogs/{id}/rank` — получить место собаки в рейтинге.

`POST /api/passports` — выдать паспорт собаке.

`GET /api/passports/number/{number}` — найти паспорт по номеру.

`POST /api/exhibitions` — создать выставку.

`GET /api/exhibitions/{id}` — получить выставку с протоколом.

`GET /api/exhibitions/by-city?city=` — найти выставки по городу.

`POST /api/participations` — зарегистрировать участие собаки в выставке с оценкой и местом.

`GET /api/participations/by-dog-name?name=` — найти участия по имени собаки.

`GET /api/participations/results?exhibitionId=` — получить протокол выставки.

`GET /api/participations/podium?exhibitionId=` — получить призёров выставки на местах 1–3.

Даты передаём в формате `YYYY-MM-DD`. Для `gender` используем `MALE` или `FEMALE`.
