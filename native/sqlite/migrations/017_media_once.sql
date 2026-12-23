-- WESH Media 1, notas de voz de una escucha: cuándo se oyó en este teléfono. Al empezar a sonar se
-- borran sus fragmentos cifrados, y la fila queda para mostrar "Escuchada" y para no volver a pedirla.
ALTER TABLE media ADD COLUMN played_at_ms INTEGER CHECK (played_at_ms IS NULL OR played_at_ms >= 0);
