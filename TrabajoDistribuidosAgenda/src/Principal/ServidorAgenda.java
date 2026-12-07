package Principal;
import java.io.*;
import java.net.*;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.*;

public class ServidorAgenda {

    public static final int PUERTO_TCP = 9090;
    public static final int PUERTO_UDP = 4446;
    public static final String CARPETA_ADJUNTOS = "adjuntos";

    private final List<Evento> agenda;
    private final List<SocketAddress> suscriptoresUDP = new ArrayList<>();
    private DatagramSocket socketUDP;
    private int contadorId = 1;

    /**
     * Inicializa el servidor cargando los eventos persistidos en disco si existen
     * y abriendo el canal UDP para registro de notificaciones.
     *
     * @pre true.
     * @post La lista interna de eventos queda inicializada con "agenda_backup.xml" (si existe),
     *       contadorId se ajusta por encima del máximo ID cargado, se asegura la carpeta de adjuntos
     *       y arranca el hilo receptor de registros UDP.
     */
    public ServidorAgenda() {
        List<Evento> cargados = new ArrayList<>();
        try {
            cargados = GestorXML.cargarDesdeXML("agenda_backup.xml", true);
        } catch (Exception e) {
            System.err.println("Aviso: No se pudo cargar agenda_backup.xml (" + e.getMessage() + "). Se inicia agenda vacía.");
        }
        this.agenda = cargados;

        int maxId = 0;
        for (Evento ev : this.agenda) {
            try {
                if (ev.getId().startsWith("ev")) {
                    int num = Integer.parseInt(ev.getId().substring(2));
                    if (num > maxId) maxId = num;
                }
            } catch (NumberFormatException ignored) {}
        }
        this.contadorId = maxId + 1;

        File dirAdjuntos = new File(CARPETA_ADJUNTOS);
        if (!dirAdjuntos.exists()) {
            dirAdjuntos.mkdirs();
        }

        iniciarServidorUDP();
    }

    /**
     * Punto de entrada principal del servidor TCP concurrente.
     *
     * @pre args != null.
     * @post Abre el ServerSocket en PUERTO_TCP y delega cada nueva conexión entrante
     *       a una instancia de AtenderDispositivo ejecutada en un pool de hilos dinámico.
     */
    public static void main(String[] args) {
        ServidorAgenda servidor = new ServidorAgenda();
        ExecutorService pool = Executors.newCachedThreadPool();

        try (ServerSocket serverSocket = new ServerSocket(PUERTO_TCP)) {
            System.out.println("ServidorAgenda escuchando en TCP:" + PUERTO_TCP + " | UDP:" + PUERTO_UDP);

            while (true) {
                Socket socket = serverSocket.accept();
                pool.execute(new AtenderDispositivo(socket, servidor));
            }
        } catch (IOException e) {
            System.err.println("Error en el servidor principal: " + e.getMessage());
        } finally {
            pool.shutdown();
        }
    }

    /**
     * Inicia un hilo demonio con DatagramSocket para registrar las direcciones UDP de los dispositivos.
     *
     * @pre true.
     * @post El socketUDP escucha en PUERTO_UDP y añade a suscriptoresUDP cada dispositivo que envíe "REGISTRO".
     */
    private void iniciarServidorUDP() {
        try {
            socketUDP = new DatagramSocket(PUERTO_UDP);
            Thread hiloUDP = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buffer = new byte[1024];
                    while (!socketUDP.isClosed()) {
                        try {
                            DatagramPacket paquete = new DatagramPacket(buffer, buffer.length);
                            socketUDP.receive(paquete);
                            String msg = new String(paquete.getData(), 0, paquete.getLength(), "UTF-8");
                            if (msg.startsWith("REGISTRO")) {
                                synchronized (suscriptoresUDP) {
                                    SocketAddress dir = paquete.getSocketAddress();
                                    if (!suscriptoresUDP.contains(dir)) {
                                        suscriptoresUDP.add(dir);
                                    }
                                }
                            }
                        } catch (IOException ignored) {}
                    }
                }
            });
            hiloUDP.setDaemon(true);
            hiloUDP.start();
        } catch (SocketException e) {
            System.err.println("No se pudo abrir el socket UDP en puerto " + PUERTO_UDP + ": " + e.getMessage());
        }
    }

    /**
     * Devuelve los eventos visibles para un usuario filtrados por vista temporal y tipo.
     *
     * @pre usuario != null && !usuario.isEmpty() && vista != null && fechaRef != null && filtro != null.
     * @post Devuelve una lista nueva con los eventos que cumplen los criterios de visibilidad,
     *       rango temporal y tipo, sin modificar el estado de la agenda.
     */
    public synchronized List<Evento> listarEventos(String usuario, String vista, LocalDate fechaRef, String filtro) {
        LocalDate rangoIni;
        LocalDate rangoFin;

        if (vista.equalsIgnoreCase("DIA")) {
            rangoIni = fechaRef;
            rangoFin = fechaRef;
        } else if (vista.equalsIgnoreCase("SEMANA")) {
            rangoIni = fechaRef.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            rangoFin = fechaRef.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
        } else {
            rangoIni = fechaRef.withDayOfMonth(1);
            rangoFin = fechaRef.withDayOfMonth(fechaRef.lengthOfMonth());
        }

        List<Evento> resultado = new ArrayList<>();
        for (Evento ev : agenda) {
            if (!ev.esVisiblePara(usuario)) continue;
            if (!filtro.equalsIgnoreCase("TODOS") && !ev.getTipo().equalsIgnoreCase(filtro)) continue;

            LocalDate evIni = ev.getInicio().toLocalDate();
            LocalDate evFin = ev.getFin().toLocalDate();
            if (!evFin.isBefore(rangoIni) && !evIni.isAfter(rangoFin)) {
                resultado.add(ev);
            }
        }
        return resultado;
    }

    /**
     * Busca eventos visibles para un usuario por palabra clave y rango de fechas opcional.
     *
     * @pre usuario != null && !usuario.isEmpty() && texto != null.
     * @post Devuelve los eventos visibles cuyo título o descripción contienen el texto
     *       y cuya fecha se solapa con [fechaIni, fechaFin] si ambos límites son no nulos.
     */
    public synchronized List<Evento> buscarEventos(String usuario, String texto, LocalDate fechaIni, LocalDate fechaFin) {
        String clave = texto.trim().toLowerCase();
        List<Evento> resultado = new ArrayList<>();

        for (Evento ev : agenda) {
            if (!ev.esVisiblePara(usuario)) continue;

            boolean coincideTexto = clave.isEmpty()
                    || ev.getTitulo().toLowerCase().contains(clave)
                    || (ev.getDescripcion() != null && ev.getDescripcion().toLowerCase().contains(clave));
            if (!coincideTexto) continue;

            if (fechaIni != null && fechaFin != null) {
                LocalDate evIni = ev.getInicio().toLocalDate();
                LocalDate evFin = ev.getFin().toLocalDate();
                if (evFin.isBefore(fechaIni) || evIni.isAfter(fechaFin)) continue;
            }
            resultado.add(ev);
        }
        return resultado;
    }

    /**
     * Crea y registra un nuevo evento de forma atómica, persiste el backup XML,
     * escribe en el historial y emite una notificación push UDP.
     *
     * @pre titulo != null && !titulo.isEmpty() && inicio != null && fin != null && !fin.isBefore(inicio) &&
     *      tipo != null && creador != null && !creador.isEmpty().
     * @post El nuevo evento queda añadido a la agenda con un ID único "evN" y versión 1,
     *       se actualiza "agenda_backup.xml", se registra en "historial.txt" y se notifica por UDP si es compartido.
     */
    public Evento crearEvento(String titulo, String descripcion, LocalDateTime inicio, LocalDateTime fin,
                              String tipo, String creador, List<String> participantesExtra) {
        Evento nuevo;
        synchronized (this) {
            String nuevoId = "ev" + (contadorId++);
            nuevo = new Evento(nuevoId, titulo, descripcion, inicio, fin, tipo, creador, 1);

            if (tipo.equalsIgnoreCase("compartido") && participantesExtra != null) {
                for (String p : participantesExtra) {
                    if (p != null && !p.trim().isEmpty()) {
                        nuevo.addParticipante(p.trim());
                    }
                }
            }
            agenda.add(nuevo);
            persistirEstadoSeguro();
        }

        GestorXML.registrarHistorial(creador, "CREAR_EVENTO", nuevo.getId() + " (" + titulo + ")");
        if (tipo.equalsIgnoreCase("compartido")) {
            enviarNotificacionUDP(nuevo.getId(), "CREAR", creador);
        }
        return nuevo;
    }

    /**
     * Modifica un evento existente validando permisos y control optimista de versiones para evitar conflictos.
     *
     * @pre idEvento != null && usuario != null && versionEsperada >= 1 &&
     *      nuevoTitulo != null && !nuevoTitulo.isEmpty() &&
     *      nuevoInicio != null && nuevoFin != null && !nuevoFin.isBefore(nuevoInicio).
     * @post Si el evento no existe o el usuario no tiene permiso, devuelve "ERROR:...".
     *       Si versionEsperada != evento.getVersion(), devuelve "CONFLICTO:<versionActual>".
     *       Si coincide, actualiza el evento, incrementa la versión, guarda el XML y notifica por UDP.
     */
    public String editarEvento(String idEvento, String usuario, int versionEsperada,
                               String nuevoTitulo, String nuevaDesc,
                               LocalDateTime nuevoInicio, LocalDateTime nuevoFin,
                               String nuevoTipo, List<String> nuevosParticipantes) {
        boolean notificar = false;
        int nuevaVersion = 0;

        synchronized (this) {
            Evento objetivo = buscarPorIdSinLock(idEvento);
            if (objetivo == null) return "ERROR:NO_EXISTE";
            if (!objetivo.esVisiblePara(usuario)) return "ERROR:SIN_PERMISO";
            if (objetivo.getVersion() != versionEsperada) return "CONFLICTO:" + objetivo.getVersion();

            objetivo.setTitulo(nuevoTitulo);
            objetivo.setDescripcion(nuevaDesc);
            objetivo.setInicio(nuevoInicio);
            objetivo.setFin(nuevoFin);
            objetivo.setTipo(nuevoTipo);
            if (nuevoTipo.equalsIgnoreCase("compartido") && nuevosParticipantes != null) {
                for (String p : nuevosParticipantes) {
                    if (p != null && !p.trim().isEmpty()) {
                        objetivo.addParticipante(p.trim());
                    }
                }
            }
            objetivo.incrementarVersion();
            nuevaVersion = objetivo.getVersion();
            notificar = objetivo.getTipo().equalsIgnoreCase("compartido");
            persistirEstadoSeguro();
        }

        GestorXML.registrarHistorial(usuario, "EDITAR_EVENTO", idEvento + " v" + nuevaVersion);
        if (notificar) {
            enviarNotificacionUDP(idEvento, "EDITAR", usuario);
        }
        return "OK:" + nuevaVersion;
    }

    /**
     * Elimina un evento de la agenda si el usuario tiene permiso.
     *
     * @pre idEvento != null && !idEvento.isEmpty() && usuario != null && !usuario.isEmpty().
     * @post Si el evento existe y es visible/editable por el usuario, se elimina de la agenda,
     *       se actualiza el backup XML, se anota en el historial y devuelve "OK".
     */
    public String borrarEvento(String idEvento, String usuario) {
        boolean eraCompartido = false;
        synchronized (this) {
            Iterator<Evento> it = agenda.iterator();
            boolean encontrado = false;
            while (it.hasNext()) {
                Evento ev = it.next();
                if (ev.getId().equals(idEvento)) {
                    if (!ev.esVisiblePara(usuario)) return "ERROR:SIN_PERMISO";
                    eraCompartido = ev.getTipo().equalsIgnoreCase("compartido");
                    it.remove();
                    persistirEstadoSeguro();
                    encontrado = true;
                    break;
                }
            }
            if (!encontrado) return "ERROR:NO_EXISTE";
        }

        GestorXML.registrarHistorial(usuario, "BORRAR_EVENTO", idEvento);
        if (eraCompartido) {
            enviarNotificacionUDP(idEvento, "BORRAR", usuario);
        }
        return "OK";
    }

    /**
     * Registra un archivo adjunto en un evento existente y actualiza la persistencia XML.
     *
     * @pre idEvento != null && usuario != null && adjunto != null.
     * @post Si el evento existe y el usuario participa en él, añade el adjunto, incrementa la versión,
     *       actualiza el backup XML, registra en el historial y devuelve true; false en caso contrario.
     */
    public boolean registrarAdjunto(String idEvento, String usuario, Evento.Adjunto adjunto) {
        boolean eraCompartido = false;
        synchronized (this) {
            Evento ev = buscarPorIdSinLock(idEvento);
            if (ev == null || !ev.esVisiblePara(usuario)) return false;
            ev.addAdjunto(adjunto);
            ev.incrementarVersion();
            eraCompartido = ev.getTipo().equalsIgnoreCase("compartido");
            persistirEstadoSeguro();
        }

        GestorXML.registrarHistorial(usuario, "SUBIR_ADJUNTO",
                idEvento + " -> " + adjunto.getNombre() + " (" + adjunto.getCategoria() + ")");
        if (eraCompartido) {
            enviarNotificacionUDP(idEvento, "ADJUNTO", usuario);
        }
        return true;
    }

    /**
     * Obtiene un evento por su identificador de forma segura para lectura.
     *
     * @pre idEvento != null && usuario != null.
     * @post Devuelve el objeto Evento si existe y es visible para el usuario; null en caso contrario.
     */
    public synchronized Evento obtenerEvento(String idEvento, String usuario) {
        Evento ev = buscarPorIdSinLock(idEvento);
        if (ev != null && ev.esVisiblePara(usuario)) {
            return ev;
        }
        return null;
    }

    /**
     * Exporta a una cadena XML todos los eventos visibles para un usuario concreto.
     *
     * @pre usuario != null && !usuario.isEmpty().
     * @post Devuelve un String XML bien formado con todos los eventos visibles para el usuario.
     */
    public synchronized String exportarXMLUsuario(String usuario) throws Exception {
        List<Evento> visibles = new ArrayList<>();
        for (Evento ev : agenda) {
            if (ev.esVisiblePara(usuario)) {
                visibles.add(ev);
            }
        }
        return GestorXML.exportarAStringXML(visibles);
    }

    /**
     * Envía una notificación push por UDP a todos los dispositivos registrados mediante DatagramSocket.
     *
     * @pre idEvento != null && accion != null && autor != null.
     * @post Emite un datagrama UDP con formato "NOTIFY|<idEvento>|<accion>|<autor>" a cada dirección en suscriptoresUDP.
     */
    public void enviarNotificacionUDP(String idEvento, String accion, String autor) {
        if (socketUDP == null || socketUDP.isClosed()) return;
        try {
            byte[] datos = ("NOTIFY|" + idEvento + "|" + accion + "|" + autor).getBytes("UTF-8");
            synchronized (suscriptoresUDP) {
                for (SocketAddress dir : suscriptoresUDP) {
                    DatagramPacket paquete = new DatagramPacket(datos, datos.length, dir);
                    socketUDP.send(paquete);
                }
            }
        } catch (IOException e) {
            System.err.println("Error al emitir notificación UDP: " + e.getMessage());
        }
    }

    /**
     * Busca un evento por ID asumiendo que el hilo actual posee el monitor de this.
     *
     * @pre idEvento != null.
     * @post Devuelve el Evento con el id coincidente o null si no existe.
     */
    private Evento buscarPorIdSinLock(String idEvento) {
        for (Evento ev : agenda) {
            if (ev.getId().equals(idEvento)) return ev;
        }
        return null;
    }

    /**
     * Vuelca el estado actual de la agenda al fichero XML de backup.
     *
     * @pre El hilo actual posee el monitor de this.
     * @post El fichero "agenda_backup.xml" queda sincronizado con el contenido actual de la lista agenda.
     */
    private void persistirEstadoSeguro() {
        try {
            GestorXML.guardarBackupXML(agenda);
        } catch (Exception e) {
            System.err.println("Error guardando backup XML: " + e.getMessage());
        }
    }
}