/*
 * Launcher académico en el paquete por defecto. Delega en la aplicación de terminal del File
 * System distribuido.
 */
import io.github.rajami1205.filesystem.presentation.FileSystemApplication;

public final class myFileSystem {
    /** Impide construir el launcher académico. */
    private myFileSystem() {}

    /**
     * Delega el arranque al punto de entrada del File System.
     *
     * @param args argumentos de la llamada
     */
    public static void main(String[] args) {
        FileSystemApplication.main(args);
    }
}
