# Directorio de amigos en Render (guia paso a paso)

Esta carpeta tiene todo lo que hace falta para que dos amigos jueguen desde internet sin pagar nada:

- `DirectoryServer.java`: el servidor de directorio (solo guarda anuncios en memoria).
- `Dockerfile`: le dice a Render como compilar y arrancar el servidor.
- `render.yaml`: le dice a Render que cree un servicio web gratis.
- `README.md`: esta guia.

El servidor **no** aloja el mundo. Solo apunta la IP y el puerto del anfitrion para que su amigo lo encuentre. La partida va directa de un PC a otro.

---

## 1. Subir los archivos a GitHub

1. Entra en <https://github.com> e inicia sesion (o crea una cuenta gratis).
2. Pulsa el boton verde **New** para crear un repositorio.
3. Rellena:
   - **Repository name**: `bedrock-friends-directory`
   - **Public** (publico; asi Render puede leerlo sin configurar nada mas)
   - No marques "Add a README file".
4. Pulsa **Create repository**.
5. En la pagina del repositorio nuevo pulsa **uploading an existing file** (o **Add file > Upload files**).
6. Arrastra estos 4 archivos de esta carpeta (`tools/ref-directory/`):
   - `DirectoryServer.java`
   - `Dockerfile`
   - `render.yaml`
   - `README.md`
7. Abajo escribe un mensaje (por ejemplo `directorio para mundos de amigos`) y pulsa **Commit changes**.

Comprueba que en la pagina principal del repositorio se ven los 4 archivos sueltos (sin carpetas).

---

## 2. Crear la cuenta de Render

1. Entra en <https://render.com> y pulsa **Get Started** / **Sign Up**.
2. Elige **Sign up with GitHub** y autoriza a Render cuando lo pida.
3. No pide tarjeta para el plan gratis. Si alguna pantalla intenta venderte un plan pago, busca la opcion **Free** / **Hobby**.

---

## 3. Desplegar el directorio

1. En el panel de Render pulsa **New +** y luego **Blueprint**.
   - Si no ves Blueprint, usa **New + > Web Service** y salta al paso 4 alternativo.
2. Pulsa **Connect GitHub** (o **Configure account**), elige **Only select repositories**, selecciona `bedrock-friends-directory` y autoriza.
3. Selecciona el repositorio. Render leera `render.yaml` y mostrara un servicio llamado `bedrock-friends-directory` con plan **Free**.
   - Si Render avisa que ese nombre ya esta ocupado, cambia el nombre antes de aplicar (o edita `name:` en `render.yaml` en GitHub por uno unico, por ejemplo `bedrock-friends-directory-tunombre`, y vuelve a intentarlo).
4. Pulsa **Apply** o **Deploy Blueprint**.
5. Espera 2 a 5 minutos. En **Logs** veras algo como:
   - `Compiling...`
   - `Deploying...`
   - `Friend worlds directory listening on 0.0.0.0:10000`
   - Y arriba el estado **Live**.

### Paso 4 alternativo (Web Service manual)

Si Blueprint no aparece:

1. **New + > Web Service** > conecta el repositorio `bedrock-friends-directory`.
2. **Runtime**: `Docker`.
3. **Instance Type / Plan**: `Free`.
4. **Health Check Path**: `/health`.
5. En **Environment Variables** anade `PORT` = `10000` (si ya aparece, no lo dupliques).
6. Pulsa **Create Web Service** y espera a **Live**.

---

## 4. Apuntar la URL

1. Arriba en la pagina del servicio de Render veras una URL tipo:
   `https://bedrock-friends-directory.onrender.com`
   (el nombre depende del que hayas puesto; copia la tuya con `https://` y sin `/` al final).
2. Abrela en el navegador. Debe salir:
   `{"ok":true,"service":"bedrock-friends-directory"}`
   Si no carga a la primera, espera 1 minuto y recarga: el plan gratis duerme el servicio tras 15 minutos sin uso y tarda ~1 minuto en despertar.
3. Prueba tambien `https://TU-URL.onrender.com/health`: debe salir `{"ok":true}`.

---

## 5. Conectar el mod

**Opcion A (recomendada): pasame la URL.** Envia la URL `https://...onrender.com` en el chat. Con eso la pongo como valor por defecto del mod, compilo y el jar funciona sin editar nada.

**Opcion B (probar ya): editar la configuracion.**

1. Abre Minecraft una vez con el mod (para que se cree el archivo) y cierralo.
2. Abre `config/bedrockify/bedrockifyClient.json` con el Bloc de notas.
3. Busca `"friendWorlds"` y deja el bloque asi (respetando comas y comillas):

```json
"friendWorlds": {
  "autoHost": true,
  "directoryUrl": "https://TU-URL.onrender.com",
  "ipEchoUrl": "https://api.ipify.org"
}
```

4. Guarda. Los dos amigos tienen que usar la misma URL (o el mismo jar con la URL ya incluida).

---

## 6. Probar con dos cuentas

1. **Anfitrion**: entra a un mundo de un jugador. El mod lo abre a LAN automaticamente y, si hay internet y el router lo permite, publica la IP publica en el directorio.
2. **Invitado**: abre **Play > Worlds**. Espera hasta 15 segundos; si Render estaba dormido, la primera consulta puede tardar ~1 minuto y el mod reintenta solo.
3. Debe aparecer la tarjeta del mundo del amigo (con su nombre debajo). Pulsa la tarjeta para entrar.
4. Tambien sale el boton **Join game** en **Social** si el amigo esta en linea.
5. Los dos deben tenerse como amigos en Minecraft (la amistad se comprueba en los dos sentidos).

### Si no aparece la tarjeta

- Abre `TU-URL.onrender.com/health` en el navegador. Si no responde, Render estaba dormido: espera 1 minuto y vuelve a mirar Play > Worlds.
- Comprueba que `directoryUrl` este bien escrito en los dos clientes (o que ambos usen el jar con la URL por defecto).
- Comprueba que el anfitrion tiene al invitado en su lista de amigos y el invitado tiene al anfitrion en la suya.
- Si el anfitrion esta en una red con CGNAT (muchos proveedores moviles o de fibra), un firewall estricto o una red de hotel/universidad, el directorio no puede entrar al puerto y no se vera fuera de la LAN. En ese caso el mod sigue funcionando en la misma red local. Solucion real: abrir el puerto TCP manualmente en el router o usar un plan que permita reenviar puertos (no hay relevo/TURN en esta version).

---

## 7. Cuanto cuesta y que pasa al dormir

- Plan **Free** de Render: 0 USD, sin tarjeta, 750 horas al mes, 512 MB.
- Si nadie usa el juego 15 minutos, el directorio se duerme. Se despierta solo con la siguiente consulta (~1 minuto).
- Al cerrar el mundo, el mod borra su anuncio de inmediato. Si el juego se cuelga, el anuncio caduca solo a los 90 segundos.
- El servidor no guarda nada en disco: si Render lo reinicia o se hace un redeploy, las entradas desaparecen y los clientes vuelven a publicar/consultar.
- El directorio solo reenvia anuncios de amigos; no aloja mundos ni guarda contraseñas ni tokens.

## Probar el servidor en local (opcional, para desarrolladores)

```bash
# Directo desde el archivo (JDK 25):
java --add-modules jdk.httpserver tools/ref-directory/DirectoryServer.java --dev-auth --port 8080
# O compilado:
javac --add-modules jdk.httpserver -d /tmp/dirsrv tools/ref-directory/DirectoryServer.java
java --add-modules jdk.httpserver -cp /tmp/dirsrv DirectoryServer --dev-auth --port 8080
curl http://127.0.0.1:8080/health
```

`--dev-auth` acepta `X-MC-Server-Id: dev:<uuid>` y permite probar contra localhost. Nunca lo uses en Render. El contrato completo de la API esta en `docs/host-directory.md`.
