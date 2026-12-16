import Image from "next/image";

import InstallCommand from "../components/install-command";

const repository = "https://github.com/n1ckoates/agent-minecraft";

export default function Home() {
  return (
    <>
      <header>
        <h1>
          <Image
            src="/cube.svg"
            alt=""
            width={40}
            height={40}
            loading="eager"
          />
          agent-minecraft
        </h1>
        <nav aria-label="Project">
          <a href={`${repository}#readme`}>Docs</a>
          <a href={repository}>GitHub</a>
        </nav>
      </header>

      <main>
        <div>
          <p className="intro">
            A command-line tool that lets coding agents control real Minecraft
            clients and render builds and assets.
          </p>
          <InstallCommand />

          <nav aria-label="Guides">
            <ol>
              <li>
                <a href={`${repository}#first-session`}>
                  <h2>Live sessions</h2>
                  <p>
                    Move a player, inspect the world, capture screenshots or
                    record videos, and more in Minecraft: Java Edition.
                  </p>
                </a>
              </li>
              <li>
                <a href={`${repository}#build-and-asset-previews`}>
                  <h2>Build and asset previews</h2>
                  <p>
                    Render worlds, blocks, items, and textures without launching
                    the game. Validate resource packs and test post-processing
                    shaders with Minecraft’s own code.
                  </p>
                </a>
              </li>
              <li>
                <a href={`${repository}#for-coding-agents`}>
                  <h2>Agent skill</h2>
                  <p>
                    Teach your agent to test a local server and compare
                    screenshots from multiple players.
                  </p>
                </a>
              </li>
            </ol>
          </nav>
        </div>

        <figure>
          <Image
            src="/cottage.svg"
            alt="Cottage and a spruce tree on a 12 by 9 block grid."
            width={620}
            height={516}
            loading="eager"
          />
          <figcaption>
            <i>Fig. 1</i> A cottage in block coordinates
          </figcaption>
        </figure>
      </main>
    </>
  );
}
