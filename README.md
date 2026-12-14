# ModetUploader

Aplicación Android en Kotlin (`com.ahugovelez.modetuploader`) compatible con Android 9 (`targetSdk 28`, `minSdk 21`) que vigila una carpeta local configurable del dispositivo, espera a que cada `.mp4` termine de escribirse y lo envía sin `caption` a un chat o grupo de Telegram mediante `sendVideo` (OkHttp `4.12.0`), eliminando el archivo local si la subida es correcta.

## Configuración en tiempo de ejecución

Al abrir la app en el teléfono puedes modificar y guardar en caliente (sin recompilar):
- **Token del Bot de Telegram** (`BOT_TOKEN`).
- **ID de Chat / Grupo** (`CHAT_ID`, por ejemplo `-1001234567890`).
- **Directorio local de videos (`.mp4`)**: puedes escribir la ruta manualmente (por defecto `/storage/emulated/0/ipwebcam_videos/modet`) o seleccionarla con el botón **Elegir carpeta del dispositivo** (compatible con almacenamiento interno y tarjeta SD en Android 9).

Al pulsar **Guardar y aplicar cambios**, los valores quedan persistidos en `SharedPreferences` y el servicio `VideoWatcherService` reinicia el `FileObserver` sobre la nueva carpeta inmediatamente.

## Compilación en GitHub (GitHub Actions)

Este repositorio ya incluye el workflow `.github/workflows/build.yml`. Al subir los archivos a la rama `main`, GitHub compilará el APK automáticamente y podrás descargarlo desde la pestaña **Actions -> Build APK -> Artifacts**.

## Uso en el teléfono (Motorola e6 play / Android 9)

1. Instala el APK generado e inicia la app una vez.
2. Concede los permisos de almacenamiento (`READ_EXTERNAL_STORAGE` y `WRITE_EXTERNAL_STORAGE`).
3. Acepta la exclusión de optimización de batería (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
4. Ajusta si lo deseas el Token del Bot, el ID de Chat y la carpeta local, y pulsa **Guardar y aplicar cambios**.
5. El servicio permanecerá activo en segundo plano con notificación silenciosa y arrancará tras reinicios (`BOOT_COMPLETED`).
