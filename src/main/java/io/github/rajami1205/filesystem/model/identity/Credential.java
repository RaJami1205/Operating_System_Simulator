/*
 * Mantiene una copia de salt y hash con un ciclo de vida explícito. Permite verificar o codificar
 * la credencial y borrar su material temporal.
 */
package io.github.rajami1205.filesystem.model.identity;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;

/** Copia propia de las credenciales v1. El consumidor la cierra tras verificar o preparar los datos. */
public final class Credential implements AutoCloseable {
    public static final int ALGORITHM = 1, ITERATIONS = 600000, SALT_BYTES = 16, HASH_BYTES = 32;
    private final byte[] salt;
    private final byte[] hash;

    /**
     * Valida y copia el salt y el hash.
     *
     * @param salt salt de la credencial
     * @param hash hash de la contraseña
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Credential(byte[] salt, byte[] hash) {
        if (salt.length != SALT_BYTES || hash.length != HASH_BYTES)
            throw new IllegalArgumentException("Invalid credential length");
        this.salt = salt.clone();
        this.hash = hash.clone();
    }

    /**
     * Obtiene una copia independiente del salt.
     *
     * @return bytes de una copia independiente del salt
     */
    public byte[] saltCopy() { return salt.clone(); }
    /**
     * Compara el resultado derivado con el hash almacenado.
     *
     * @param derived resultado de la derivación
     * @return coincidencia con el valor esperado
     */
    public boolean matches(byte[] derived) { return MessageDigest.isEqual(hash, derived); }
    /**
     * Comprueba si ambas credenciales conservan los mismos valores.
     *
     * @param other credencial con la que se compara
     * @return true si ambas credenciales coinciden
     */
    public boolean same(Credential other) {
        return MessageDigest.isEqual(salt, other.salt) & MessageDigest.isEqual(hash, other.hash);
    }
    /**
     * Escribe el material de la credencial en el registro.
     *
     * @param destination destino de la operación
     */
    public void encode(ByteBuffer destination) { destination.put(salt).put(hash); }
    /** Borra las copias sensibles retenidas. */
    @Override public void close() {
        Arrays.fill(salt, (byte) 0);
        Arrays.fill(hash, (byte) 0);
    }
}
