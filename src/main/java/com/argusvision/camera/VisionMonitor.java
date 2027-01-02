package com.argusvision.camera;

import org.opencv.core.*;
import org.opencv.imgproc.CLAHE;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.videoio.VideoCapture;

import com.argusvision.util.ConfigLoader;
import com.argusvision.util.FileLogger;
import com.argusvision.util.VisionContext;
import com.argusvision.util.VisionEventSender;

import java.awt.Color;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class VisionMonitor {

	//private static final int CAMERA_INDEX = 0;
	private static final int CAMERA_INDEX = ConfigLoader.getCameraIndex();
	private static final Size FRAME_SIZE = new Size(640, 480);
	/** Intervalo fixo de envio de frame (1 segundo) */
	private static final long FRAME_SEND_INTERVAL_SEC = 1;

	/** Intervalo mínimo entre eventos de rosto */
	private static final long FACE_SEND_INTERVAL_MS = 1000;

	/** Sem rosto só é avisado depois disso: uma falha isolada do detector não conta. */
	private static final long NO_FACE_DELAY_MS = 2000;

	/** Erros seguidos (cerca de 1 por segundo) até desistir da câmera. */
	private static final int MAX_FAILURES = 10;

	private final FaceDetectorYN faceDetector;
	private final HeadPose headPose = new HeadPose();
	private long lastFaceSeen = System.currentTimeMillis();
	private long lastMeasureLog = 0;
	private final VisionOutput output;
	private final VisionEventSender eventSender;

	private final String studentName;
	private final String examName;

	private volatile boolean running;
	private VideoCapture camera;

	private String lastFaceStatus = "";
	private long lastFaceSentTime = 0;

	/** Scheduler exclusivo para envio de frames */
	private ScheduledExecutorService frameScheduler;

	/** Último frame capturado (sempre sobrescrito) */
	private volatile Mat lastFrame;

	private String pendingFaceStatus = "";
	private long pendingSince = 0;

	private static final long FACE_STABLE_TIME_MS = 700; // tempo mínimo estável

//    private final BackgroundSubtractorMOG2 motionDetector;
//    private boolean motionDetected = false;

//    private long lastFaceSentTime = 0;
//   private static final long FACE_SEND_INTERVAL = 1000; // 1 segundo

	public VisionMonitor(String student, String exam, String session, VisionOutput output) {
		this.studentName = student;
		this.examName = exam;
		this.output = output;

		// VisionContext.init(student, exam, session);

		this.eventSender = new VisionEventSender();
		this.faceDetector = loadDetector("facedetector/face_detection_yunet_2023mar.onnx");
		// this.motionDetector = Video.createBackgroundSubtractorMOG2();

		this.frameScheduler = Executors.newSingleThreadScheduledExecutor();
		// gui.setIdentity(student, exam);
		output.addLog("Detector de rosto YuNet carregado");
		output.addLog("Vision iniciado para " + student + " | " + exam);
		FileLogger.logTxt("[VISION] Inicializado: " + student + " | " + exam + " | " + session);
		FileLogger.logJson("vision", "INIT", 0);
	}

	/**
	 * Carrega o modelo YuNet dos recursos do projeto.
	 */
	private FaceDetectorYN loadDetector(String path) {
		try (InputStream is = getClass().getClassLoader().getResourceAsStream(path)) {
			if (is == null)
				throw new RuntimeException("Modelo não encontrado: " + path);

			Path temp = Files.createTempFile("yunet-", ".onnx");
			temp.toFile().deleteOnExit();
			Files.copy(is, temp, StandardCopyOption.REPLACE_EXISTING);

			// confiança mínima 0,7
			return FaceDetectorYN.create(temp.toString(), "", FRAME_SIZE, 0.7f, 0.3f, 50);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/**
	 * Inicia o monitoramento da câmera e o scheduler de envio de frames.
	 */
	public void start() {
		running = true;

		startFrameScheduler();
		startVisionLoop();
	}

	/**
	 * Loop principal de captura e processamento de visão. NÃO faz envio de rede.
	 */
	private void startVisionLoop() {
		new Thread(() -> {

			this.camera = new VideoCapture(CAMERA_INDEX);

			if (!camera.isOpened()) {
				output.setStatus("Sem Webcam");
				eventSender.sendEventAsync("vision", "SEM_WEBCAM");
				FileLogger.logTxt("[VISION] Webcam não disponível");
				FileLogger.logJson("vision", "SEM_WEBCAM", 1);
				return;
			}

			output.setStatus("Monitorando");

			Mat frame = new Mat();
			Mat resized = new Mat();

			int failures = 0;
			try {
				while (running) {
					// um erro isolado (ex.: falta de memória por um instante) não derruba a câmera
					try {
						if (!camera.read(frame) || frame.empty()) {
							throw new IllegalStateException("a câmera não entregou imagem");
						}
						Imgproc.resize(frame, resized, FRAME_SIZE);
						detectFace(resized);

						synchronized (this) {
							if (lastFrame != null) lastFrame.release();
							lastFrame = resized.clone();
						}
						output.updateFrame(resized);
						failures = 0;
						sleep(33);
					} catch (Exception e) {
						failures++;
						System.err.println("Erro no loop de visão (" + failures + "/" + MAX_FAILURES + "): " + e.getMessage());
						if (failures >= MAX_FAILURES) {
							break;
						}
						sleep(1000);
					}
				}
			} finally {
				if (camera != null && camera.isOpened()) {
					camera.release();
				}
				frame.release();
				resized.release();
				output.setStatus("Encerrado");

				// parou sem ninguém pedir: avisa o professor e fecha, em vez de reenviar a última imagem
				if (running) {
					eventSender.sendEventAsync("vision", "SEM_WEBCAM");
					FileLogger.logJson("vision", "SEM_WEBCAM", 1);
					stop();
					sleep(1500);
					System.exit(2);
				}
			}
		}, "VisionLoop").start();
	}

	/**
	 * Scheduler responsável por enviar frames em intervalo fixo.
	 */
	private void startFrameScheduler() {
	    if (frameScheduler == null) {
			System.out.println("Inicializando frameScheduler...");
	        System.out.println("Recriando frameScheduler...");
	        frameScheduler = Executors.newSingleThreadScheduledExecutor();
	    }
	    if (frameScheduler == null) {
	        System.out.println("ERRO: frameScheduler ainda está null!");
	    }

	    frameScheduler.scheduleAtFixedRate(() -> {
	        Mat frameCopy;

	        synchronized (this) {
	            if (lastFrame == null || lastFrame.empty()) return;
	            frameCopy = lastFrame.clone();
	        }

	        try {
	            String base64 = FrameEncoder.encodeToBase64(frameCopy);
	            eventSender.updateVisionFrame(studentName, examName, base64);
	            eventSender.flushLatestFrame();
	        } finally {
	            frameCopy.release();
	        }

		}, 0, FRAME_SEND_INTERVAL_SEC, TimeUnit.SECONDS);
	}

	/**
	 * Detecção e classificação de posição do rosto. Eventos são enviados apenas
	 * quando: - o status muda - ou o intervalo mínimo expira
	 */
	private void detectFace(Mat frame) {
		Mat faces = new Mat();
		try {
			faceDetector.detect(frame, faces);
			if (faces.rows() == 0) {
				// contraluz ou pouca luz: tenta de novo com o contraste realçado
				Mat enhanced = enhanceContrast(frame);
				faceDetector.detect(enhanced, faces);
				enhanced.release();
			}

			String status;
			Color color;
			long time = System.currentTimeMillis();

			if (faces.rows() == 0) {
				if (time - lastFaceSeen < NO_FACE_DELAY_MS) {
					return;
				}
				status = "SEM_ROSTO";
				color = Color.RED;
			} else {
				lastFaceSeen = time;

				// com mais de uma pessoa na imagem, vale o maior rosto (o mais próximo)
				float[] face = largestFace(faces);
				double[] points = new double[10];
				for (int i = 0; i < 10; i++) {
					points[i] = face[4 + i];
				}
				status = headPose.classify(points);

				color = new Color(0, 150, 0);
				Imgproc.rectangle(frame, new Rect((int) face[0], (int) face[1], (int) face[2], (int) face[3]),
						new Scalar(color.getBlue(), color.getGreen(), color.getRed()), 2);

				if (time - lastMeasureLog >= 1000) {
					lastMeasureLog = time;
					System.out.println("[Rosto] " + headPose.measures() + " -> " + status);
				}
				if (status == null) {
					return; // ainda calibrando
				}
			}

			long now = System.currentTimeMillis();

			/*
			 * Se o status mudou, começamos a contar o tempo de estabilidade
			 */
			if (!status.equals(pendingFaceStatus)) {
				pendingFaceStatus = status;
				pendingSince = now;
				return;
			}

			/*
			 * Se o status ainda não ficou estável tempo suficiente, ignoramos
			 */
			if (now - pendingSince < FACE_STABLE_TIME_MS) {
				return;
			}

			if (!status.equals(lastFaceStatus) && now - lastFaceSentTime >= FACE_SEND_INTERVAL_MS) {
				eventSender.sendEventAsync("vision", status);

				output.updateFaceStatus(status, color);
				output.addLog("[" + studentName + "] Rosto: " + status);

				FileLogger.logTxt("[Rosto] " + status);
				FileLogger.logJson("Rosto", status, 2);

				lastFaceStatus = status;
				lastFaceSentTime = now;
			}
		} finally {
			faces.release();
		}
	}

	/**
	 * Realça o contraste por regiões (CLAHE) só no brilho, sem mexer nas cores.
	 * Usado apenas na detecção: a imagem enviada ao professor é a original.
	 */
	static Mat enhanceContrast(Mat image) {
		Mat lab = new Mat();
		Imgproc.cvtColor(image, lab, Imgproc.COLOR_BGR2Lab);
		List<Mat> channels = new ArrayList<>();
		Core.split(lab, channels);

		CLAHE clahe = Imgproc.createCLAHE(3.0, new Size(8, 8));
		clahe.apply(channels.get(0), channels.get(0));

		Core.merge(channels, lab);
		Mat result = new Mat();
		Imgproc.cvtColor(lab, result, Imgproc.COLOR_Lab2BGR);

		channels.forEach(Mat::release);
		clahe.collectGarbage();
		lab.release();
		return result;
	}

	private static float[] largestFace(Mat faces) {
		float[] best = null;
		float[] row = new float[faces.cols()];
		for (int i = 0; i < faces.rows(); i++) {
			faces.get(i, 0, row);
			if (best == null || row[2] * row[3] > best[2] * best[3]) {
				best = row.clone();
			}
		}
		return best;
	}

	public void stop() {
		running = false;

		if(camera != null && camera.isOpened()) {
			camera.release();
		}

		if (frameScheduler != null) {
			frameScheduler.shutdownNow();
		}

		eventSender.sendEventAsync("vision", "VISION_ENCERRADO");
		FileLogger.logTxt("[VISION] Encerrado");
		FileLogger.logJson("vision", "STOPPED", 0);
		new Thread(() -> {
			try {
				Thread.sleep(500);
				eventSender.shutdown();
			}catch(InterruptedException e) {
				eventSender.shutdown();
			}
		}).start();
	}

	private void sleep(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException ignored) {
		}
	}
}
