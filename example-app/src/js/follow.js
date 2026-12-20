// The follow view: a flat view of the playing equirectangular video, drawn with WebGL, pointed at a
// direction and as wide as a field of view. Its left-to-right axis stays level, so its top points
// up wherever it looks; straight overhead or underfoot its top points along the yaw it is given.

const VERTEX = `
attribute vec2 corner;
varying vec2 at;
void main() {
  at = corner;
  gl_Position = vec4(corner, 0.0, 1.0);
}`;

// Each pixel's direction through the view, then that direction's place in the equirectangular frame.
const FRAGMENT = `
precision highp float;
varying vec2 at;
uniform sampler2D frame;
uniform vec3 forward;
uniform vec3 right;
uniform vec3 up;
uniform vec2 halfSize;
const float PI = 3.141592653589793;
void main() {
  vec3 d = normalize(forward + right * at.x * halfSize.x + up * at.y * halfSize.y);
  float yaw = atan(d.x, d.z);
  float pitch = atan(d.y, length(d.xz));
  gl_FragColor = texture2D(frame, vec2(fract((yaw / PI + 1.0) / 2.0), 0.5 - pitch / PI));
}`;

const RAD = Math.PI / 180;

/** The margin added to a row's field of view, and the narrowest and widest the view is drawn. */
export const MARGIN = 1.4;
export const NARROWEST = 20;
export const WIDEST = 150;

/** The view's angle across its shorter side for a row's field of view: the margin added, kept between the limits. */
export function viewAngle(fieldOfView) {
  return Math.min(WIDEST, Math.max(NARROWEST, fieldOfView * MARGIN));
}

/** The direction the view faces and the two across it, for a yaw and pitch in degrees. */
export function axes(yaw, pitch) {
  const y = yaw * RAD;
  const p = pitch * RAD;
  const forward = [Math.cos(p) * Math.sin(y), Math.sin(p), Math.cos(p) * Math.cos(y)];
  // Along the yaw, so the view stays upright and stays defined over the poles.
  const right = [Math.cos(y), 0, -Math.sin(y)];
  const up = [
    forward[1] * right[2] - forward[2] * right[1],
    forward[2] * right[0] - forward[0] * right[2],
    forward[0] * right[1] - forward[1] * right[0],
  ];
  return { forward, right, up };
}

function compile(gl, type, source) {
  const shader = gl.createShader(type);
  gl.shaderSource(shader, source);
  gl.compileShader(shader);
  if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(shader));
  return shader;
}

/** Draws `video` into `canvas`, or returns undefined where the WebView has no WebGL. */
export function followView(canvas, video) {
  const gl = canvas.getContext('webgl');
  if (!gl) return undefined;
  const program = gl.createProgram();
  gl.attachShader(program, compile(gl, gl.VERTEX_SHADER, VERTEX));
  gl.attachShader(program, compile(gl, gl.FRAGMENT_SHADER, FRAGMENT));
  gl.linkProgram(program);
  gl.useProgram(program);
  gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
  const corner = gl.getAttribLocation(program, 'corner');
  gl.enableVertexAttribArray(corner);
  gl.vertexAttribPointer(corner, 2, gl.FLOAT, false, 0, 0);
  gl.bindTexture(gl.TEXTURE_2D, gl.createTexture());
  // A video's size is rarely a power of two, which WebGL 1 can only clamp.
  for (const [name, value] of [
    [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE],
    [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE],
    [gl.TEXTURE_MIN_FILTER, gl.LINEAR],
    [gl.TEXTURE_MAG_FILTER, gl.LINEAR],
  ])
    gl.texParameteri(gl.TEXTURE_2D, name, value);
  const where = Object.fromEntries(
    ['forward', 'right', 'up', 'halfSize'].map((name) => [name, gl.getUniformLocation(program, name)]),
  );

  /** Draws the frame showing now, facing `yaw` and `pitch`, `angle` degrees across its shorter side. */
  return function draw({ yaw, pitch, angle }) {
    const rect = canvas.getBoundingClientRect();
    const width = Math.round(rect.width * devicePixelRatio);
    const height = Math.round(rect.height * devicePixelRatio);
    if (!width || !height || video.readyState < 2) return;
    if (canvas.width !== width || canvas.height !== height) Object.assign(canvas, { width, height });
    gl.viewport(0, 0, width, height);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGB, gl.RGB, gl.UNSIGNED_BYTE, video);
    const { forward, right, up } = axes(yaw, pitch);
    const half = Math.tan((angle / 2) * RAD);
    gl.uniform3fv(where.forward, forward);
    gl.uniform3fv(where.right, right);
    gl.uniform3fv(where.up, up);
    const shorter = Math.min(width, height);
    gl.uniform2f(where.halfSize, (half * width) / shorter, (half * height) / shorter);
    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  };
}
