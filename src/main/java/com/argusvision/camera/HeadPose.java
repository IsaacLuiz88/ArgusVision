package com.argusvision.camera;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Estima para onde a cabeça está virada a partir de cinco pontos do rosto (olhos,
 * nariz e cantos da boca). Os nomes ESQUERDA e DIREITA são os do ALUNO.
 *
 * As medidas neutras mudam de pessoa para pessoa e com a altura da câmera, por
 * isso os primeiros quadros de frente servem de referência (calibração).
 */
public class HeadPose {

	/** Quanto o nariz precisa sair do meio (em distâncias entre os olhos). */
	static final double YAW_LIMIT = 0.25;
	/** Quanto o nariz precisa subir ou descer entre os olhos e a boca. */
	static final double PITCH_LIMIT = 0.12;
	static final int CALIBRATION_FRAMES = 20;

	private final List<Double> yawSamples = new ArrayList<>();
	private final List<Double> pitchSamples = new ArrayList<>();
	private Double yawBase;
	private double pitchBase;

	private double yaw;
	private double pitch;

	/**
	 * Pontos na imagem original da câmera (sem espelhar), na ordem do YuNet:
	 * olho direito, olho esquerdo, nariz, canto direito e esquerdo da boca (x, y).
	 *
	 * @return ROSTO_CENTRO, ROSTO_ESQUERDA, ROSTO_DIREITA, ROSTO_CIMA,
	 *         ROSTO_BAIXO, ou null enquanto calibra
	 */
	public String classify(double[] p) {
		double eyesX = (p[0] + p[2]) / 2, eyesY = (p[1] + p[3]) / 2;
		double dx = p[2] - p[0], dy = p[3] - p[1];
		double eyeDistance = Math.hypot(dx, dy);
		if (eyeDistance < 1) {return null;}

		// eixos do próprio rosto: inclinar a cabeça de lado não muda as medidas
		double ux = dx / eyeDistance, uy = dy / eyeDistance;
		double mouthX = (p[6] + p[8]) / 2, mouthY = (p[7] + p[9]) / 2;
		double noseSide = (p[4] - eyesX) * ux + (p[5] - eyesY) * uy;
		double noseDown = -(p[4] - eyesX) * uy + (p[5] - eyesY) * ux;
		double mouthDown = -(mouthX - eyesX) * uy + (mouthY - eyesY) * ux;
		if (mouthDown < 1) {return null;}

		yaw = noseSide / eyeDistance;
		pitch = noseDown / mouthDown;

		if (yawBase == null) {
			// só quadros razoavelmente de frente viram referência
			if (Math.abs(yaw) < YAW_LIMIT) {
				yawSamples.add(yaw);
				pitchSamples.add(pitch);
			}
			if (yawSamples.size() < CALIBRATION_FRAMES) {return null;}
			yawBase = median(yawSamples);
			pitchBase = median(pitchSamples);
		}

		double side = yaw - yawBase;
		double vertical = pitch - pitchBase;
		// vale o desvio mais forte em relação ao próprio limite
		if (Math.abs(side) > YAW_LIMIT && Math.abs(side) / YAW_LIMIT >= Math.abs(vertical) / PITCH_LIMIT) {
			// na imagem da câmera, a esquerda do aluno fica à direita
			return side > 0 ? "ROSTO_ESQUERDA" : "ROSTO_DIREITA";
		}
		if (Math.abs(vertical) > PITCH_LIMIT) {
			return vertical < 0 ? "ROSTO_CIMA" : "ROSTO_BAIXO";
		}
		return "ROSTO_CENTRO";
	}

	/** Valores medidos, para ajustar os limites depois de um teste real. */
	public String measures() {
		if (yawBase == null) {return "calibrando " + yawSamples.size() + "/" + CALIBRATION_FRAMES;}
		return String.format("lado=%+.2f altura=%+.2f", yaw - yawBase, pitch - pitchBase);
	}

	private static double median(List<Double> values) {
		List<Double> sorted = new ArrayList<>(values);
		Collections.sort(sorted);
		return sorted.get(sorted.size() / 2);
	}
}
