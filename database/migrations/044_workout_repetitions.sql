ALTER TABLE workout_records
  ADD COLUMN repetitions INT,
  ADD CONSTRAINT ck_workout_repetitions CHECK(repetitions > 0);
