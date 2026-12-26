package api;

import java.util.Map;

import model.Panel;

/** Testzugang zu paketinternen Teilen von {@link VerwaltungEndpoints}. */
public final class VerwaltungEndpointsZugang {

	private VerwaltungEndpointsZugang() {
	}

	public static Map<String, Object> panelJson(Panel p) {
		return VerwaltungEndpoints.panelJson(p);
	}
}
