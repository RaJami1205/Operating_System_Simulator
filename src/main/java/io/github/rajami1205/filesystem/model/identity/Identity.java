/*
 * Define los registros públicos de identidad y aplica los permisos de propietario y grupo de DAC.
 */
package io.github.rajami1205.filesystem.model.identity;

import io.github.rajami1205.filesystem.model.disk.DirectoryEntry;
import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import io.github.rajami1205.filesystem.model.disk.Fcb;
import java.util.regex.Pattern;

public final class Identity {
    /** Impide construir el contenedor de identidades. */
    private Identity() {}
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_-]{0,31}");

    /**
     * Comprueba el nombre de cuenta o grupo.
     *
     * @param value valor que se incorpora
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static void name(String value) {
        if (value == null || !NAME.matcher(value).matches()) throw new IllegalArgumentException("Invalid identity name");
    }

    /**
     * Comprueba el nombre completo y su longitud codificada.
     *
     * @param value valor que se incorpora
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static void fullName(String value) {
        if (value == null || DirectoryEntry.utf8Length(value, 128) == 0 || value.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid full name");
    }

    public record Group(int gid, String name, long created) {
        /**
         * Valida los atributos del grupo.
         *
         * @param gid identificador del grupo
         * @param name nombre exacto que se procesa
         * @param created timestamp de creación
         * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
         */
        public Group {
            Identity.name(name);
            if (gid < 0 || gid >= DiskGeometry.GROUP_COUNT) throw new IllegalArgumentException("Invalid GID");
        }
    }

    /** Metadata persistente sin secretos. La autenticación establece la autoridad por separado. */
    public record User(int uid, int gid, int home, String name, String fullName, long created) {
        /**
         * Valida los atributos del usuario.
         *
         * @param uid identificador del usuario
         * @param gid identificador del grupo
         * @param home directorio HOME asociado
         * @param name nombre exacto que se procesa
         * @param fullName nombre completo del usuario
         * @param created timestamp de creación
         * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
         */
        public User {
            Identity.name(name);
            Identity.fullName(fullName);
            if (uid < 0 || uid >= DiskGeometry.USER_COUNT || gid < 0 || gid >= DiskGeometry.GROUP_COUNT
                    || (uid == 0) != (gid == 0) || home <= 0)
                throw new IllegalArgumentException("Invalid user identifiers");
        }

        /**
         * Aplica DAC dando prioridad al propietario sobre el grupo.
         *
         * @param resource recurso sujeto a comprobación
         * @param mask bits de permiso exigidos
         * @throws SecurityException si los bits de propietario o grupo no conceden la máscara solicitada
         */
        public void require(Fcb resource, int mask) {
            if (uid == 0) return;
            int bits = 0;
            if (resource.owner() == uid) bits = resource.mode() >> 3;
            else if (resource.group() == gid || resource.group() == 1) bits = resource.mode() & 7;
            if ((bits & mask) != mask) throw new SecurityException("Access denied");
        }
    }
}
