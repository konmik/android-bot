CREATE TABLE meal_versions (
    meal_id INTEGER NOT NULL CHECK (meal_id > 0),
    revision INTEGER NOT NULL CHECK (revision > 0),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    description TEXT NOT NULL,
    calories REAL NOT NULL CHECK (calories >= 0),
    eaten_at TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    PRIMARY KEY (meal_id, revision)
);

CREATE VIEW meals AS
SELECT meal_id, revision, created_at, description, calories, eaten_at
FROM meal_versions AS current
WHERE revision = (
    SELECT MAX(revision)
    FROM meal_versions
    WHERE meal_id = current.meal_id
)
AND deleted = 0;

CREATE VIEW meal_history AS
SELECT current.*,
       previous.description AS previous_description,
       previous.calories AS previous_calories,
       previous.eaten_at AS previous_eaten_at,
       previous.deleted AS previous_deleted
FROM meal_versions AS current
LEFT JOIN meal_versions AS previous
  ON previous.meal_id = current.meal_id
 AND previous.revision = current.revision - 1;

BEGIN IMMEDIATE;
INSERT INTO meal_versions (meal_id, revision, description, calories, eaten_at)
VALUES (1, 1, 'Lunch', 500, '2026-01-01T12:00:00Z');
INSERT INTO meal_versions (meal_id, revision, description, calories, eaten_at)
VALUES (2, 1, 'Snack', 200, '2026-01-01T15:00:00Z');
COMMIT;

BEGIN IMMEDIATE;
INSERT INTO meal_versions (meal_id, revision, description, calories, eaten_at)
SELECT meal_id, revision + 1, description, 450, eaten_at
FROM meals
WHERE meal_id = 1 AND revision = 1;
COMMIT;

BEGIN IMMEDIATE;
INSERT INTO meal_versions (meal_id, revision, description, calories, eaten_at, deleted)
SELECT old.meal_id, latest.revision + 1,
       old.description, old.calories, old.eaten_at, old.deleted
FROM meal_versions AS old
JOIN meal_versions AS latest ON latest.meal_id = old.meal_id
WHERE old.meal_id = 1 AND old.revision = 1
  AND latest.revision = 2
  AND latest.revision = (
      SELECT MAX(revision) FROM meal_versions WHERE meal_id = old.meal_id
  );
COMMIT;

BEGIN IMMEDIATE;
INSERT INTO meal_versions (meal_id, revision, description, calories, eaten_at, deleted)
SELECT meal_id, revision + 1, description, calories, eaten_at, 1
FROM meals
WHERE meal_id = 1 AND revision = 3;
COMMIT;

BEGIN IMMEDIATE;
INSERT INTO meal_versions (meal_id, revision, description, calories, eaten_at, deleted)
SELECT old.meal_id, latest.revision + 1,
       old.description, old.calories, old.eaten_at, old.deleted
FROM meal_versions AS old
JOIN meal_versions AS latest ON latest.meal_id = old.meal_id
WHERE old.meal_id = 1 AND old.revision = 2
  AND latest.revision = 4
  AND latest.revision = (
      SELECT MAX(revision) FROM meal_versions WHERE meal_id = old.meal_id
  );
COMMIT;
