// 한 사람을 점 하나로 찍는다. 무리마다 위에서 아래로 한 줄을 채우고 오른쪽으로 넘어간다.

export const [EMPTY, INK, BLUE, SPENT, TAKEN] = [0, 1, 2, 3, 4];

// 같은 색도 사람마다 조금씩 다르게 찍는다. 그래야 칠한 면이 아니라 모여 있는 사람으로 보인다.
const TONES = [
  [0xededea, 0xe8e8e5, 0xf2f2ef],
  [0x121212, 0x20201f, 0x2e2e2d, 0x191918],
  [0x1c3fc2, 0x2c50ce, 0x1634ac, 0x3a5ed8],
  [0xff8a00],
  [0xd0d0cc, 0xc9c9c5, 0xd6d6d2],
].map(tones => tones.map(rgb => (0xff000000 | (rgb & 0xff) << 16 | rgb & 0xff00 | rgb >> 16) >>> 0));

const GRAINS = 252; // 3과 4로 나누어떨어져서 어느 색에서나 결이 고르게 섞인다.
const LEAST_HEIGHT = 340;
const TURN_MS = 500; // 화면이 서버를 다시 읽는 간격과 같다.
const still = matchMedia('(prefers-reduced-motion: reduce)');

export class Crowd {
  /**
   * @param groups 무리마다 { canvas, people }. people은 그 무리의 사람 번호다
   * @param onpaint 다시 찍을 때마다 부른다
   */
  constructor(groups, onpaint) {
    this.groups = groups;
    this.onpaint = onpaint;
    const count = groups.reduce((sum, { people }) => sum + people.length, 0);
    this.shown = new Uint8Array(count); // 지금 찍혀 있는 색
    this.tone = Uint8Array.from({ length: count }, () => Math.random() * GRAINS); // 사람마다 뽑아 둔 수. 색의 결과 크게 찍을 사람을 이것으로 고른다
  }

  /** 점의 크기와 자리를 정한다. 무리를 쌓은 높이가 너무 납작하지 않은 가장 작은 크기로 고른다. */
  layout(width) {
    const ratio = devicePixelRatio;
    // 점은 기기의 픽셀에 딱 맞아야 번지지 않는다. 가로세로를 1×1, 2×1, 2×2, 3×2, 3×3 차례로 키워 본다.
    let step = 1, wide, tall, cols, rows;
    do {
      step++;
      [wide, tall] = [Math.ceil(step / 2), Math.floor(step / 2)];
      cols = Math.floor(width * ratio / wide);
      rows = this.groups.map(({ people }) => Math.ceil(people.length / cols));
    } while (rows.reduce((a, b) => a + b) * tall / ratio < LEAST_HEIGHT);

    this.size = { wide: wide / ratio, tall: tall / ratio };
    this.groups.forEach((group, g) => {
      const { canvas, people } = group;
      // 딱 나누어떨어지지 않으면 오른쪽 줄들을 한 명씩 짧게 세운다. 그래야 두 무리의 오른쪽 끝이 맞는다.
      const long = people.length - cols * (rows[g] - 1);
      group.cells = Uint32Array.from(people, (_, i) => {
        const j = i - long * rows[g];
        const [col, row] = j < 0 ? [Math.floor(i / rows[g]), i % rows[g]] : [long + Math.floor(j / (rows[g] - 1)), j % (rows[g] - 1)];
        return row * cols + col;
      });
      Object.assign(canvas, { width: cols, height: rows[g] });
      Object.assign(canvas.style, { width: `${cols * this.size.wide}px`, height: `${rows[g] * this.size.tall}px` });
      group.pen = canvas.getContext('2d');
      group.image = group.pen.createImageData(cols, rows[g]);
      group.pixels = new Uint32Array(group.image.data.buffer);
    });
    this.paint();
  }

  /** 그 사람의 점이 제 무리의 그림에서 위로부터 얼마나 떨어져 있나 */
  top(person) {
    const { cells, people, image } = this.groups.find(({ people }) => people.includes(person));
    return Math.floor(cells[people.indexOf(person)] / image.width) * this.size.tall;
  }

  /**
   * 사람마다 [next]의 색으로 바꾼다. 다음에 읽을 때까지 나눠 바꿔서 0.5초마다 뚝뚝 끊겨 보이지 않게 한다.
   * 멈춤과 풀기는 지급에 적는 한 줄이라 받은 사람 모두가 한꺼번에 바뀐다. 그래서 검정과 파랑 사이는 바로 바꾼다.
   */
  turn(next, atOnce) {
    cancelAnimationFrame(this.frame);
    if (this.next) this.shown.set(this.next); // 앞의 것을 다 바꾸지 못했으면 마저 바꾼다.
    this.next = next;
    const changed = TONES.map(() => []);
    next.forEach((color, person) => {
      const was = this.shown[person];
      if (color === was) return;
      if (atOnce || still.matches || (was === INK && color === BLUE) || (was === BLUE && color === INK)) this.shown[person] = color;
      else changed[color].push(person);
    });
    const done = changed.map(() => 0), start = performance.now();
    const step = now => {
      const part = Math.min(1, Math.max(0, (now - start) / TURN_MS));
      changed.forEach((people, color) => {
        while (done[color] < people.length * part) this.shown[people[done[color]++]] = color;
      });
      this.paint();
      if (part < 1 && changed.some(people => people.length > 0)) this.frame = requestAnimationFrame(step);
    };
    step(start);
  }

  paint() {
    for (const { people, cells, pen, image, pixels } of this.groups) {
      if (!image) return;
      const spent = [];
      pixels.fill(0); // 크게 찍은 점은 사람이 없는 칸까지 번질 수 있다.
      people.forEach((person, i) => {
        const color = this.shown[person], tones = TONES[color];
        pixels[cells[i]] = tones[this.tone[person] % tones.length];
        if (color === SPENT) spent.push(i);
      });
      // 이미 써 버린 사람은 드물어서 점 하나로는 묻힌다. 그래서 네 칸으로 크게 찍는다. 많을 때도 그러면 거의 모두가 쓴 것처럼 보이므로,
      // 찍은 넓이가 그림의 20분의 1에 이르면 한 칸짜리를 차츰 섞는다. 한꺼번에 줄이면 쓴 사람이 줄어든 것처럼 보인다.
      const big = (people.length / 20 - spent.length) / 3 / spent.length;
      const { width, height } = image;
      for (const i of spent) {
        if (this.tone[people[i]] >= big * GRAINS) continue;
        const [col, row] = [Math.min(cells[i] % width, width - 2), Math.min(Math.floor(cells[i] / width), height - 2)];
        for (const near of [0, 1, width, width + 1]) pixels[row * width + col + near] = TONES[SPENT][0];
      }
      pen.putImageData(image, 0, 0);
    }
    this.onpaint();
  }
}
