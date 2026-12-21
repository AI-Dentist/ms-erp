package com.dentalplatform.erp.configsecurity.application.patientaccount;

public class PatientAccountException extends RuntimeException {
    private final String classification;

    public PatientAccountException(String classification, String message) {
        super(message);
        this.classification = classification;
    }

    public String classification() { return classification; }

    public static PatientAccountException conflict() {
        return new PatientAccountException("CONFLICT", "El paciente o el username ya tiene una cuenta");
    }

    public static PatientAccountException unavailable() {
        return new PatientAccountException("SERVICE_UNAVAILABLE", "El servicio de identidad no está disponible");
    }
}
