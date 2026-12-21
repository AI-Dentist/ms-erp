-- Patient accounts are optional and cannot be shared between users.
ALTER TABLE usuarios ADD COLUMN paciente_id UUID UNIQUE REFERENCES pacientes(id);
INSERT INTO roles (codigo, nombre, descripcion)
VALUES ('PACIENTE', 'Paciente', 'Acceso a datos propios del paciente')
ON CONFLICT (codigo) DO NOTHING;
